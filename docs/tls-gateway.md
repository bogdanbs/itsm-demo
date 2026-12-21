# TLS at the Gateway

Before: everything is plain HTTP. Keycloak warns at every start
(`hostname is configured to use HTTP`) and on every request (`Non-secure
context detected; cookies are not secured`). Passwords and tokens cross the
tunnel unencrypted.

After: the Gateway terminates TLS for `itsm.itsm.test` and `keycloak.itsm.test`
on port 443 and redirects HTTP to HTTPS. Behind the Gateway, inside the cluster,
traffic stays HTTP for now (the mesh step later encrypts pod to pod).

## Where the certificate comes from

A public CA (Let's Encrypt) can't issue for `.test` names, so this setup has its
own CA:

```
itsm-demo local CA (self-signed, 10 years, may only sign *.itsm.test)
  ├── trusted by Windows (browsers) ............ imported once, T1
  ├── trusted by the app's JVM (OIDC calls) .... truststore built at pod start, T5
  └── key in the cluster: cert-manager ClusterIssuer, T2
        └── Certificate itsm-tls (90 days, renewed automatically)
              └── used by the Gateway's HTTPS listener, T3
```

- **cert-manager** issues and renews the server certificate. The same tool works
  with Let's Encrypt in a real environment; only the issuer changes.
- **The CA is created outside the cluster** and kept in the repo: the public
  certificate in plain text (`k8s/tls/itsm-ca.crt`, it's public by definition),
  the key SOPS-encrypted like the other secrets. A cluster rebuild then reuses the
  same CA, and Windows doesn't have to trust a new one each time.
- **A name constraint** limits the CA to `itsm.test` and its subdomains. Your
  Windows will trust this CA as a root; if its key ever leaked, without the
  constraint it could sign a certificate for any site you visit. Browsers and
  Windows enforce the constraint.

## T0. Prerequisites

`openssl` is on the PATH (FireDaemon OpenSSL 3). The `minikube tunnel` runs as
before.

## T1. The CA

```powershell
New-Item -ItemType Directory -Force secrets-local/tls, k8s/tls
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -noenc -days 3650 `
  -subj "/CN=itsm-demo local CA" `
  -addext "basicConstraints=critical,CA:TRUE,pathlen:0" `
  -addext "keyUsage=critical,keyCertSign,cRLSign" `
  -addext "nameConstraints=critical,permitted;DNS:itsm.test" `
  -keyout secrets-local/tls/itsm-ca.key -out k8s/tls/itsm-ca.crt
openssl x509 -in k8s/tls/itsm-ca.crt -noout -subject -enddate -ext basicConstraints,nameConstraints
```

- `-noenc`: the key file itself is unencrypted; it gets encrypted with SOPS
  right below and the plaintext is deleted.
- `pathlen:0`: this CA may sign server certificates, but no intermediate CAs.
- `permitted;DNS:itsm.test`: `itsm.test` and every name below it, nothing else.

The key as a Kubernetes Secret, encrypted (pattern from `encrypted-secrets.md`
E3). It goes into namespace `cert-manager`: a `ClusterIssuer` reads its Secret
from there.

```powershell
kubectl create secret tls itsm-ca -n cert-manager --cert=k8s/tls/itsm-ca.crt --key=secrets-local/tls/itsm-ca.key --dry-run=client -o yaml > secrets-local/itsm-ca.yaml
sops encrypt --filename-override secrets/k8s/itsm-ca.sops.yaml --output secrets/k8s/itsm-ca.sops.yaml secrets-local/itsm-ca.yaml
(sops decrypt secrets/k8s/itsm-ca.sops.yaml | Select-String -SimpleMatch 'tls.key:').Count   # 1: decrypts, without printing the key
Remove-Item secrets-local/itsm-ca.yaml, secrets-local/tls/itsm-ca.key
```

Trust the CA in Windows (current user, no admin needed; Windows shows a
security warning with the certificate's thumbprint, confirm it):

```powershell
Import-Certificate -FilePath k8s/tls/itsm-ca.crt -CertStoreLocation Cert:\CurrentUser\Root
```

Opera (Chromium) and `curl.exe` use the Windows store. Firefox has its own store;
with `security.enterprise_roots.enabled` (`about:config`, `true` by default) it
also loads the roots from Windows, including the current user's, but **only at
startup**: restart Firefox completely after the import, otherwise it reports the
site as risky (`SEC_ERROR_UNKNOWN_ISSUER`). If that setting is off, import the
CA into Firefox itself: Settings → Privacy & Security → Certificates → View
Certificates → Authorities → Import → `k8s/tls/itsm-ca.crt`, tick "Trust this
CA to identify websites".

To remove it later: `certmgr.msc` → Trusted Root Certification Authorities →
Certificates → `itsm-demo local CA`.

## T2. cert-manager and the issuer

Install (one manifest with CRDs, controller, webhook and cainjector; check
https://github.com/cert-manager/cert-manager/releases for a newer version):

```powershell
kubectl apply -f https://github.com/cert-manager/cert-manager/releases/download/v1.21.0/cert-manager.yaml
kubectl wait -n cert-manager --for=condition=Available deploy --all --timeout=180s
sops decrypt secrets/k8s/itsm-ca.sops.yaml | kubectl apply -f -
```

The `wait` matters: until the webhook is up, creating cert-manager resources
fails with `failed calling webhook`.

The `Get-ChildItem secrets/k8s/*.sops.yaml | ...` loop from `encrypted-secrets.md`
now includes this Secret too; it needs the `cert-manager` namespace to exist,
so after a rebuild, install cert-manager first.

New file `k8s/45-tls.yaml`, added to `kustomization.yaml`:

```yaml
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: itsm-ca
spec:
  ca:
    secretName: itsm-ca          # in namespace cert-manager
---
apiVersion: cert-manager.io/v1
kind: Certificate
metadata:
  name: itsm-tls
  namespace: istio-ingress       # next to the Gateway that uses it
spec:
  secretName: itsm-tls
  dnsNames:
    - itsm.itsm.test
    - keycloak.itsm.test
  issuerRef:
    kind: ClusterIssuer
    name: itsm-ca
  privateKey:
    algorithm: ECDSA
    size: 256
    rotationPolicy: Always       # new key at every renewal
```

- No `duration`: cert-manager's default is 90 days, renewed 30 days before
  expiry. Short-lived certificates with automatic renewal are the norm now; the
  renewal is the part worth seeing work.
- The certificate names both hosts explicitly instead of `*.itsm.test`: it
  covers exactly what the Gateway serves.

```powershell
kubectl apply -k k8s
kubectl get clusterissuer itsm-ca                 # READY True
kubectl get certificate -n istio-ingress          # itsm-tls READY True
kubectl get secret itsm-tls -n istio-ingress      # type kubernetes.io/tls, 3 data entries
```

The three entries: `tls.crt`, `tls.key`, `ca.crt`. Look at the certificate:

```powershell
kubectl get secret itsm-tls -n istio-ingress -o jsonpath='{.data.tls\.crt}' |
  ForEach-Object { [Text.Encoding]::ASCII.GetString([Convert]::FromBase64String($_)) } |
  openssl x509 -noout -subject -issuer -enddate -ext subjectAltName
```

## T3. HTTPS listener

In `k8s/40-gateway.yaml`, add a second listener to the Gateway:

```yaml
    - name: https
      protocol: HTTPS
      port: 443
      hostname: "*.itsm.test"
      tls:
        mode: Terminate
        certificateRefs:
          - name: itsm-tls
      allowedRoutes:
        namespaces:
          from: Selector
          selector:
            matchLabels: { kubernetes.io/metadata.name: itsm }
```

- `mode: Terminate`: Envoy decrypts and forwards HTTP to the backends. (The
  other mode, `Passthrough`, forwards the encrypted stream; Envoy then can't
  route by path.)
- `certificateRefs` points to a Secret in the Gateway's own namespace. A Secret
  elsewhere would need a `ReferenceGrant` there.
- The two HTTPRoutes have no `sectionName` in their `parentRefs`, so they
  attach to every listener that allows them: from now on both HTTP and HTTPS
  work. That's intended for the moment; T6 separates them.

```powershell
kubectl apply -k k8s
kubectl get gateway -n istio-ingress itsm-gateway -o jsonpath='{range .status.listeners[*]}{.name}: {.attachedRoutes} routes{"\n"}{end}'
kubectl describe gateway -n istio-ingress itsm-gateway    # Status → Listeners: conditions per listener
kubectl get svc -n istio-ingress itsm-gateway-istio      # port 443 added
```

Expected: `http: 2 routes`, `https: 2 routes`, and for `https` the conditions
`Accepted`, `ResolvedRefs`, `Programmed` all `True`. `ResolvedRefs False`
means the Secret name doesn't match, or the Certificate isn't ready yet.

Restart `minikube tunnel` (Ctrl+C, start again) so it also forwards 443. Then:

```powershell
curl.exe --ssl-revoke-best-effort -sS -o NUL -w "%{http_code} %{ssl_verify_result}\n" https://keycloak.itsm.test/realms/itsm
```

Expected `200 0` (0 = certificate verified). `curl.exe` on Windows uses
Schannel and the Windows certificate store, so this also proves T1.

Without `--ssl-revoke-best-effort` it fails with `CRYPT_E_NO_REVOCATION_CHECK
(0x80092012)`: Schannel also checks whether the certificate was revoked, and
this CA publishes no revocation list (CRL) or OCSP responder. That error
already means the chain is trusted (an untrusted one gives
`SEC_E_UNTRUSTED_ROOT`). `--ssl-revoke-best-effort` checks revocation when the
certificate says where, and skips it otherwise; `--ssl-no-revoke` would switch
it off entirely. Browsers don't fail on this. The browser at
`https://itsm.itsm.test/itsm-demo/` shows the lock; the certificate viewer shows
the chain `itsm-demo local CA` → `itsm.itsm.test`. Login still goes to
`http://keycloak...` until T4/T5.

## T4. Keycloak on HTTPS

`k8s/30-keycloak.yaml`:

- `--hostname=https://keycloak.itsm.test`
- `ITSM_BASE_URL`: `https://itsm.itsm.test` (only used by a realm import into an
  empty database, but should be right).

Keycloak itself keeps serving HTTP on 8080 (`--http-enabled=true` stays): TLS
ends at the Gateway. `--proxy-headers=xforwarded` makes Keycloak read
`X-Forwarded-Proto: https`, which Envoy sets, so it knows the original request
was secure and sets its cookies `Secure`.

The realm lives in the database, so its client settings change in the admin
console (`https://keycloak.itsm.test/admin/` after the deploy), realm `itsm` →
Clients → `itsm-web`:

- Valid redirect URIs: `https://itsm.itsm.test/itsm-demo/*`
- Web origins: `https://itsm.itsm.test`

Do T5 right after T4: from the moment Keycloak's issuer is
`https://keycloak.itsm.test/realms/itsm`, the app's login fails until its
`OIDC_PROVIDER_URL` matches.

## T5. The app: HTTPS to Keycloak, and knowing it's behind HTTPS

Three changes.

**1. WildFly must believe `X-Forwarded-Proto`.** The app builds the OIDC
`redirect_uri` from the request it sees, which is `http://...:8080` from Envoy.
In `docker/configure.cli` (image change):

```
# Behind the TLS-terminating gateway: take scheme, host and client address from X-Forwarded-*.
/subsystem=undertow/server=default-server/http-listener=default:write-attribute(name=proxy-address-forwarding, value=true)
```

Trusting these headers is only safe if nobody but the proxy can reach the
listener. Here the NetworkPolicy `itsm-demo-from-gateway` ensures that: only
the gateway pods get to port 8080.

**2. The JVM must trust the CA.** The app calls
`https://keycloak.itsm.test` server to server (discovery, token exchange). Java
doesn't use the Windows store; it has its own (`$JAVA_HOME/lib/security/cacerts`).
An init container copies that file into an emptyDir and adds the CA. The CA
certificate gets to the pod as a ConfigMap, in `kustomization.yaml`:

```yaml
configMapGenerator:
  ...
  - name: itsm-ca
    namespace: itsm
    files:
      - itsm-ca.crt=tls/itsm-ca.crt
```

`k8s/20-app.yaml`, a new init container (same `securityContext` as the others):

```yaml
        - name: build-truststore
          image: itsm-demo
          securityContext: ...
          command:
            - sh
            - -c
            - >-
              cp "$JAVA_HOME/lib/security/cacerts" /truststore/cacerts &&
              keytool -importcert -noprompt -alias itsm-demo-ca
              -file /ca/itsm-ca.crt -keystore /truststore/cacerts -storepass changeit
          volumeMounts:
            - name: truststore
              mountPath: /truststore
            - name: itsm-ca
              mountPath: /ca
              readOnly: true
```

In the `wildfly` container:

```yaml
            - name: OIDC_PROVIDER_URL
              value: https://keycloak.itsm.test/realms/itsm
            - name: JAVA_TOOL_OPTIONS
              value: -Djavax.net.ssl.trustStore=/truststore/cacerts -Djavax.net.ssl.trustStorePassword=changeit
          volumeMounts:
            ...
            - name: truststore
              mountPath: /truststore
              readOnly: true
```

and the volumes:

```yaml
        - name: truststore
          emptyDir: {}
        - name: itsm-ca
          configMap:
            name: itsm-ca
```

- Copy, not replace: the truststore keeps all public CAs and adds ours.
- `changeit` is the JDK's default truststore password. It's not a secret: a
  truststore holds only public certificates, the password only guards its
  integrity.
- `JAVA_TOOL_OPTIONS`, not `JAVA_OPTS`: WildFly's `standalone.conf` replaces all
  its default JVM options when `JAVA_OPTS` is set. Every JVM reads
  `JAVA_TOOL_OPTIONS` and logs `Picked up JAVA_TOOL_OPTIONS: ...` at start.

**3. Egress: port 443 instead of 80.** In `itsm-demo-egress`, the rule to the
gateway pods: `port: 443`. The app now talks HTTPS to the gateway, and after T6
port 80 only redirects.

Deploy (`deploy.ps1`: new image because of `configure.cli`). Check:

```powershell
kubectl logs -n itsm deploy/itsm-demo -c build-truststore          # "Certificate was added to keystore"
kubectl logs -n itsm deploy/itsm-demo -c wildfly | Select-String 'JAVA_TOOL_OPTIONS|ELY23004|PKIX'
```

Then log in through `https://itsm.itsm.test/itsm-demo/`. In the browser's
address bar during the Keycloak login page, the URL's `redirect_uri` parameter
must be `https%3A%2F%2Fitsm.itsm.test%2Fitsm-demo%2F...`. If it says `http`,
the `proxy-address-forwarding` isn't active (image not rebuilt?).

`PKIX path building failed` in the log means the JVM doesn't trust the
certificate: check the init container's log and the `JAVA_TOOL_OPTIONS` line.

## T6. HTTP only redirects

Now separate the listeners: the app routes attach to HTTPS only, and the HTTP
listener gets a single route that redirects everything.

`k8s/40-gateway.yaml`:

- `http` listener: `allowedRoutes: { namespaces: { from: Same } }`. Only routes
  from `istio-ingress` itself may attach, i.e. the platform's redirect. An app
  team can no longer serve anything over plain HTTP.
- both HTTPRoutes in `itsm`: `sectionName: https` in the `parentRefs` entry.
- a new route in `istio-ingress`:

```yaml
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: http-to-https
  namespace: istio-ingress
spec:
  parentRefs:
    - name: itsm-gateway
      sectionName: http
  rules:
    - filters:
        - type: RequestRedirect
          requestRedirect:
            scheme: https
            statusCode: 301
```

No `port` in the redirect: with a new scheme and no port, Gateway API uses the
scheme's default (443), so the `Location` has none.

```powershell
kubectl apply -k k8s
curl.exe -s -o NUL -w "%{http_code} %{redirect_url}\n" http://itsm.itsm.test/itsm-demo/
curl.exe -s -o NUL -w "%{http_code} %{redirect_url}\n" http://keycloak.itsm.test/admin/
```

Expected: `301 https://itsm.itsm.test/itsm-demo/` and
`301 https://keycloak.itsm.test/admin/`.

## T7. Check

- Browser: `http://itsm.itsm.test/itsm-demo/` ends up on HTTPS, with the lock.
  Login, tickets, logout.
- Websocket: on a ticket's details page, dev tools → Network → WS: the URL now
  starts with `wss://`, status `101`, PINGs every 30 s.
- Keycloak's log after a restart: no `hostname is configured to use HTTP`, and
  no `Non-secure context detected` on requests. With a correct configuration
  Keycloak logs no line with the hostname at all; the only URL in the start
  line is `Listening on: http://0.0.0.0:8080`, its internal listener behind the
  gateway, which stays HTTP. The public URL shows in the discovery document:
  `curl.exe --ssl-revoke-best-effort -s https://keycloak.itsm.test/realms/itsm/.well-known/openid-configuration`
  starts with `{"issuer":"https://keycloak.itsm.test/realms/itsm"`.
- Keycloak's cookies (dev tools → Application/Storage → Cookies on
  `keycloak.itsm.test`): `Secure` is set.
- Admin console at `https://keycloak.itsm.test/admin/`.
- Optional, renewal: `kubectl delete secret itsm-tls -n istio-ingress`;
  cert-manager issues a new one within seconds (new serial number, check with
  the `openssl x509` command from T2), and Envoy picks it up without a restart.

## T8. The websocket: wss instead of ws

First result of T7: on a ticket's details page the browser blocks the websocket:

```
Mixed Content: The page at 'https://itsm.itsm.test/itsm-demo/ticket-details.xhtml?...' was loaded over
HTTPS, but attempted to connect to the insecure WebSocket endpoint 'ws://itsm.itsm.test/itsm-demo/jakarta.faces.push/ticketEditChannel?...'
```

The cause is in Mojarra (WildFly's Faces implementation, 4.1.13 here). The URL for
`<f:websocket>` is built on the server by `ExternalContext#encodeWebsocketURL`,
which takes the request URL and replaces its scheme with a hard-coded `"ws"`,
for `http` and `https` alike (visible in the bytecode:
`javap -c -p -cp jakarta.faces-4.1.13.jar com.sun.faces.context.ExternalContextImpl`,
the string constant `ws\u0001`). `faces.js` in the browser passes the URL to
`new WebSocket(url)` unchanged. `proxy-address-forwarding` doesn't help: WildFly
knows the request was HTTPS (the OIDC `redirect_uri` proves it), Mojarra just
doesn't look.

The Faces API lets an application decorate the `ExternalContext` through a
factory, the same mechanism as the app's `ExceptionHandlerFactory`. New class,
e.g. `de.bintintan.itsm.common.interfaces.web.SecureWebsocketExternalContextFactory`:

```java
package de.bintintan.itsm.common.interfaces.web;

import jakarta.faces.context.ExternalContext;
import jakarta.faces.context.ExternalContextFactory;
import jakarta.faces.context.ExternalContextWrapper;

/**
 * Mojarra builds f:websocket URLs with a hard-coded "ws" scheme. Behind HTTPS
 * the browser blocks them as mixed content: use "wss" for secure requests.
 */
public class SecureWebsocketExternalContextFactory extends ExternalContextFactory {

    public SecureWebsocketExternalContextFactory(ExternalContextFactory wrapped) {
        super(wrapped);
    }

    @Override
    public ExternalContext getExternalContext(Object context, Object request, Object response) {
        return new ExternalContextWrapper(getWrapped().getExternalContext(context, request, response)) {
            @Override
            public String encodeWebsocketURL(String url) {
                String encoded = super.encodeWebsocketURL(url);
                return "https".equals(getRequestScheme()) && encoded.startsWith("ws://")
                        ? "wss://" + encoded.substring("ws://".length())
                        : encoded;
            }
        };
    }
}
```

Registered in `faces-config.xml`, inside the existing `<factory>`:

```xml
        <external-context-factory>
            de.bintintan.itsm.common.interfaces.web.SecureWebsocketExternalContextFactory
        </external-context-factory>
```

- The constructor with the wrapped factory is how Faces chains factories: it
  passes the previous one (Mojarra's) in.
- `getRequestScheme()` is `https` because of `proxy-address-forwarding` (T5).
  Without it, this fix would never trigger.
- Over plain HTTP (Compose, `http://localhost`) the URL stays `ws://`.

Deploy, then on a ticket's details page (dev tools open before opening it):
Network → WS shows `wss://itsm.itsm.test/itsm-demo/jakarta.faces.push/ticketEditChannel?...`,
status `101`, PINGs every 30 s. The gateway needs nothing for this: the
websocket upgrade is a normal HTTPS request on the `https` listener.

## Rebuild

In the order from `gateway-api.md` "Rebuild", after Istio:

1. cert-manager (T2 install and `kubectl wait`),
2. the Secrets loop (now including `itsm-ca`),
3. `deploy.ps1`.

Windows keeps trusting the CA; nothing to do there.

## Compose

Unchanged: Compose stays on `http://localhost:...`. The realm JSON's
`ITSM_BASE_URL` comes from Compose's own environment.

## Later

- `Secure` flag on the app's `JSESSIONID` cookie (`web.xml`,
  `<session-config><cookie-config><secure>true</secure>`).
- HSTS (`Strict-Transport-Security` header): with a local CA and `.test` names
  better left out, the browser remembers it.
