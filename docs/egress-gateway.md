# Egress gateway for `itsm`

Before: the app has one external dependency, the public holiday API
`date.nager.at` (ticket due date on a public holiday → warning). In Compose it
calls `https://date.nager.at` directly. In k8s `default-deny-egress` blocks every
connection out of the cluster, so the lookup fails with "Lookup failed".

After: the app's calls leave the cluster through **one** controlled exit, a
waypoint proxy in the namespace `istio-egress`:

```
 itsm-demo pod                istio-egress                       internet
 ┌─────────────────┐  HBONE   ┌──────────────────────────┐  HTTPS  ┌───────────────┐
 │ WildFly         │  (mTLS)  │ waypoint (Envoy)         │         │ date.nager.at │
 │ http://date.    │─────────►│ - checks identity + path │────────►│ :443          │
 │   nager.at  ──► │  :15008  │ - originates TLS         │         └───────────────┘
 │   ztunnel       │          └──────────────────────────┘
 └─────────────────┘
        ╳ direct to the internet: blocked by Calico (NetworkPolicy)
```

- **ServiceEntry**: registers `date.nager.at` as a known service in the mesh.
  ztunnel's DNS proxy then answers `date.nager.at` with a mesh-internal address,
  and sends the connection to the waypoint that the namespace is enrolled with.
- **TLS origination**: the app speaks plain HTTP (`http://date.nager.at`), the
  waypoint opens HTTPS to `date.nager.at:443`. The way to the waypoint is mTLS
  (HBONE) anyway. Because the waypoint sees HTTP, its AuthorizationPolicy can
  check method and path, not only the identity.
- **NetworkPolicies**: the app pod may only reach the waypoint (15008), only the
  waypoint may reach the internet (443). Without them, a pod could bypass the
  waypoint by connecting directly. The Istio docs say it plainly: the waypoint
  label "does not guarantee" that traffic goes through the waypoint.
- **Same code, different environment**: in Compose `HOLIDAY_API_MP_REST_URL` is
  `https://date.nager.at`, in k8s `http://date.nager.at`. The app's REST client
  doesn't follow redirects: if TLS origination doesn't work, Nager answers the
  plain HTTP request with `301` → `https://`, and the app shows the error instead
  of trying to get out directly.

New file `k8s/70-egress.yaml`, added to the `resources` in `kustomization.yaml`.
The steps add to it piece by piece.

## E0. Current state

```powershell
kubectl logs -n istio-system ds/ztunnel --since=10m | Select-String "dst.addr=[0-9.]+:80 "
```

After a holiday lookup in the app (open a ticket, edit, change the due date):

```
error access connection complete src.workload="itsm-demo-..." dst.addr=104.21.x.x:80
  direction="outbound" duration="10001ms" error="io error: deadline has elapsed"
```

- `dst.addr` is a real internet address: ztunnel knows nothing about
  `date.nager.at` and passes the connection through.
- Calico drops it (`default-deny-egress`), ztunnel gives up after 10 s.
- The app sees a **read** timeout (`SocketTimeoutException: Read timed out`),
  not a connect timeout: in ambient the app's connection is first taken over by
  the local ztunnel, which accepts it at once. So in the mesh `connectTimeout`
  rarely applies; `readTimeout` (3 s) is what ends the call.

## E1. The `istio-egress` namespace and the waypoint

In `k8s/70-egress.yaml`:

```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: istio-egress
  labels:
    istio.io/dataplane-mode: ambient
    istio.io/use-waypoint: waypoint     # services in this namespace go through "waypoint"
---
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: waypoint
  namespace: istio-egress
  labels:
    istio.io/waypoint-for: service
spec:
  gatewayClassName: istio-waypoint
  listeners:
    - name: mesh
      port: 15008
      protocol: HBONE
```

This is what `istioctl waypoint apply --for service --enroll-namespace -n istio-egress`
creates, written as YAML so it comes with `deploy.ps1`. To compare:
`istioctl waypoint generate --for service -n istio-egress`.

Like the ingress gateway, Istio creates a Deployment and a Service for the
Gateway (`waypoint` in `istio-egress`), with the service account `waypoint`.
Its identity is therefore `cluster.local/ns/istio-egress/sa/waypoint`.

```powershell
kubectl apply -k k8s
istioctl waypoint list -n istio-egress           # waypoint  ...  True
kubectl get pods -n istio-egress                 # waypoint-...  1/1 Running
```

## E2. ServiceEntry and TLS origination

In `k8s/70-egress.yaml`:

```yaml
---
apiVersion: networking.istio.io/v1
kind: ServiceEntry
metadata:
  name: date-nager-at
  namespace: istio-egress
spec:
  hosts: [ date.nager.at ]
  ports:
    - number: 80          # what the app calls: http://date.nager.at
      name: http
      protocol: HTTP
      targetPort: 443     # what the waypoint calls
  resolution: DNS
---
apiVersion: networking.istio.io/v1
kind: DestinationRule
metadata:
  name: date-nager-at-tls
  namespace: istio-egress
spec:
  host: date.nager.at
  trafficPolicy:
    tls:
      mode: SIMPLE        # waypoint → date.nager.at: TLS, server certificate checked
```

- The ServiceEntry is in `istio-egress`, the namespace enrolled with the
  waypoint. It is visible to all namespaces by default (`exportTo: *`), so the
  `itsm` pods use it without labels on their side.
- `SIMPLE` = ordinary TLS client, no client certificate. The waypoint checks
  Nager's certificate against the system CAs in the proxy image. The app's
  truststore (only the itsm CA) doesn't matter here.
- If the TLS handshake fails later (`upstream connect error` with a TLS
  message), add `sni: date.nager.at` under `tls`. Nager is behind Cloudflare,
  which needs the server name.

```powershell
kubectl apply -k k8s
kubectl get serviceentry date-nager-at -n istio-egress -o jsonpath='{.status.addresses}'
```

Expected: an address like `240.240.x.x`. ztunnel's DNS proxy answers with it.

**Try it: the way to the waypoint is still closed.** The WildFly image has
`curl`:

```powershell
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- `
  curl -s -m 5 -o /dev/null -w "%{http_code}\n" http://date.nager.at/api/v3/PublicHolidays/2026/CH
```

Expected: `000` after 5 s (timeout). But the ztunnel log has changed:

```powershell
kubectl logs -n istio-system ds/ztunnel --since=1m | Select-String "date.nager.at" | Select-Object -Last 2
```

Now `dst.service="date.nager.at"` and `dst.workload="waypoint-..."`: ztunnel
sends the connection to the waypoint on port 15008. The app's NetworkPolicy
doesn't allow that yet.

## E3. NetworkPolicies

**`itsm`: the app may reach the waypoint.** In `k8s/60-network-policies.yaml`,
a new rule in `itsm-demo-egress`:

```yaml
    - to:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: istio-egress }
          podSelector:
            matchLabels: { gateway.networking.k8s.io/gateway-name: waypoint }
      ports:
        - { protocol: TCP, port: 15008 }   # HBONE to the egress waypoint
```

Keycloak gets no such rule: it has no business on the internet.

**`istio-egress`: deny by default, then exactly what the waypoint needs.** In
`k8s/70-egress.yaml`:

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: default-deny
  namespace: istio-egress
spec:
  podSelector: {}
  policyTypes: [Ingress, Egress]
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: waypoint
  namespace: istio-egress
spec:
  podSelector:
    matchLabels: { gateway.networking.k8s.io/gateway-name: waypoint }
  policyTypes: [Ingress, Egress]
  ingress:
    - from:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: itsm }
          podSelector:
            matchLabels: { app: itsm-demo }
      ports:
        - { protocol: TCP, port: 15008 }
  egress:
    - to:                                   # istiod: configuration (xDS) and certificates
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: istio-system }
          podSelector:
            matchLabels: { app: istiod }
      ports:
        - { protocol: TCP, port: 15012 }
    - to:                                   # DNS: the waypoint resolves date.nager.at itself
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: kube-system }
          podSelector:
            matchLabels: { k8s-app: kube-dns }
      ports:
        - { protocol: UDP, port: 53 }
        - { protocol: TCP, port: 53 }
    - to:                                   # the internet, HTTPS only
        - ipBlock:
            cidr: 0.0.0.0/0
            except: [ 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16 ]
      ports:
        - { protocol: TCP, port: 443 }
```

- **istiod on 15012 is easy to forget.** Without it the waypoint gets no
  configuration and no certificate after its next restart (e.g. through
  `mesh-refresh.ps1`). The running pod keeps working until then, so the mistake
  shows up days later.
- **`except` the private ranges**: the waypoint may not use the internet rule to
  reach pods, Services or the minikube node. The cluster's own addresses are
  all private.
- **Kubelet probes** of the waypoint (port 15021) come from the node. Calico lets
  traffic from the node into its own pods through, as it did before ambient. The
  waypoint pod itself isn't in the ambient data plane (Istio labels it
  `istio.io/dataplane-mode=none`), so no `169.254.7.127` rule is needed.
- The holiday names are resolved twice: the app asks ztunnel's DNS proxy (gets
  the `240.240.x.x` address, no NetworkPolicy involved), the waypoint asks
  CoreDNS (gets Cloudflare's real address).

```powershell
kubectl apply -k k8s
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- `
  curl -s -m 5 -o /dev/null -w "%{http_code}\n" http://date.nager.at/api/v3/PublicHolidays/2026/CH
```

Expected: `200`. In the app: a due date on a holiday shows the warning.

If you get `301`: the request reached Nager in plain HTTP, the TLS origination
isn't active. Check the DestinationRule (`host` exactly `date.nager.at`).

**Check that it went through the waypoint:**

```powershell
kubectl exec -n istio-egress deploy/waypoint -c istio-proxy -- `
  pilot-agent request GET stats/prometheus 2>$null | Select-String "istio_requests_total.*date.nager.at"
```

The number at the end of the line grows with every lookup. The labels show the
caller (`source_principal=".../sa/itsm-demo"`) and the result
(`response_code="200"`); each response code gets its own line. Envoy's own
per-cluster counters (`upstream_rq_total`) aren't there: Istio keeps only a
small set of Envoy stats by default. `2>$null` hides pilot-agent's
`GOMEMLIMIT` startup message.

## E4. AuthorizationPolicy: who may call what

So far every pod in the mesh that can reach the waypoint gets out, and with any
method and path. The waypoint enforces L7 policies attached to the ServiceEntry.
In `k8s/70-egress.yaml` (not `65-mesh.yaml`: that file is for the `itsm`
namespace):

```yaml
---
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: date-nager-at
  namespace: istio-egress
spec:
  targetRefs:
    - kind: ServiceEntry
      group: networking.istio.io
      name: date-nager-at
  action: ALLOW
  rules:
    - from:
        - source:
            principals: [ cluster.local/ns/itsm/sa/itsm-demo ]
      to:
        - operation:
            methods: [ GET ]
            paths: [ /api/v3/PublicHolidays/* ]
```

- `targetRefs` instead of `selector`: the policy applies to traffic **to** the
  ServiceEntry, and the waypoint enforces it. A `selector` policy would be
  enforced by ztunnel at L4 and couldn't check paths (`authorization-policies.md`).
- `*` at the end of a path is a prefix match.
- As before: once an ALLOW policy applies, everything else is denied. The
  waypoint answers with `403` and the body `RBAC: access denied`. In the app
  that ends up in `HolidayApiExceptionMapper` (`Remote API error (403)`).

```powershell
kubectl apply -k k8s
```

**Tests from the app pod:**

```powershell
# allowed
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- `
  curl -s -o /dev/null -w "%{http_code}\n" http://date.nager.at/api/v3/PublicHolidays/2026/CH
# other path: 403
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- `
  curl -s -o /dev/null -w "%{http_code}\n" http://date.nager.at/api/v3/AvailableCountries
# other method: 403
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- `
  curl -s -o /dev/null -w "%{http_code}\n" -X POST http://date.nager.at/api/v3/PublicHolidays/2026/CH
```

**Test with another identity:** a pod with `sa/default` in `itsm`. It needs a
temporary NetworkPolicy to reach the waypoint, and a temporary rule on the
waypoint's side:

```powershell
@'
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: egress-test, namespace: itsm }
spec:
  podSelector: { matchLabels: { run: egress-test } }
  policyTypes: [Egress]
  egress:
    - to:
        - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: istio-egress } }
          podSelector: { matchLabels: { gateway.networking.k8s.io/gateway-name: waypoint } }
      ports: [ { protocol: TCP, port: 15008 } ]
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: egress-test, namespace: istio-egress }
spec:
  podSelector: { matchLabels: { gateway.networking.k8s.io/gateway-name: waypoint } }
  policyTypes: [Ingress]
  ingress:
    - from:
        - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: itsm } }
          podSelector: { matchLabels: { run: egress-test } }
      ports: [ { protocol: TCP, port: 15008 } ]
'@ | kubectl apply -f -

kubectl run egress-test -n itsm --rm -it --restart=Never --image=curlimages/curl `
  --labels="run=egress-test" -- `
  curl -s -w "\n%{http_code}\n" http://date.nager.at/api/v3/PublicHolidays/2026/CH
```

Expected: `RBAC: access denied` and `403`. Same path, same method as the app,
only the identity differs. No DNS rule is needed: ztunnel's DNS proxy answers
for `date.nager.at`.

```powershell
kubectl delete networkpolicy egress-test -n itsm
kubectl delete networkpolicy egress-test -n istio-egress
```

## E5. Bypass attempt

Can the app get out without the waypoint? Directly with HTTPS to Nager's real
address:

```powershell
Resolve-DnsName date.nager.at -Type A | Select-Object -First 1 IPAddress   # e.g. 104.21.75.63
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- `
  curl -s -m 5 -o /dev/null -w "%{http_code}\n" --resolve date.nager.at:443:<IP> `
  https://date.nager.at/api/v3/PublicHolidays/2026/CH
```

Expected: `000` after 5 s. ztunnel doesn't know the destination (an IP address,
port 443, not the ServiceEntry) and passes it through. Calico drops it, because
`itsm-demo-egress` has no rule for the internet. The ztunnel log shows the same
`deadline has elapsed` as in E0.

The same for an internal pod that tries to get out through the waypoint to
another host: `curl http://example.com` from the app pod. There's no
ServiceEntry for `example.com`, so ztunnel doesn't route it to the waypoint,
and Calico drops it. Only hosts with a ServiceEntry go through the waypoint, and
the waypoint's NetworkPolicy only lets it out on 443.

## E6. Optional: access log of the waypoint

Istio doesn't write access logs by default. For the egress waypoint they're
useful: one line per external call, with method, path and status. In
`k8s/70-egress.yaml`, with the other `istio-egress` resources (it only
configures the egress waypoint, so it doesn't belong in `65-mesh.yaml`):

```yaml
---
apiVersion: telemetry.istio.io/v1
kind: Telemetry
metadata:
  name: access-log
  namespace: istio-egress
spec:
  accessLogging:
    - providers: [ { name: envoy } ]
```

```powershell
kubectl apply -k k8s
kubectl logs -n istio-egress deploy/waypoint --since=5m | Select-String "date.nager.at"
```

A line looks like this (shortened):

```
"GET /api/v3/PublicHolidays/2027/CH HTTP/1.1" 200 ... "date.nager.at" "104.21.75.63:443"
inbound-vip|80|http|date.nager.at ... 240.240.0.1:80 <app-pod-ip>:<port> ...
```

- `104.21.75.63:443`: the Nager address the waypoint connected to. It changes
  between calls: Cloudflare answers with several addresses.
- `inbound-vip|80|http|date.nager.at`: the cluster. On a waypoint the traffic
  is "inbound" to the service address, hence not `outbound|...`.
- `240.240.0.1:80`: the ServiceEntry address the app got from ztunnel's DNS
  proxy.
- `<app-pod-ip>`: the caller, only as an address. The default log format has no
  SPIFFE identity; for that, use `istio_requests_total` from E3
  (`source_principal`).
- A denied call from E4 shows `403` and `rbac_access_denied_matched_policy[none]`.

## Rebuild

Nothing new to install: waypoints are part of the ambient profile. `istio-egress`
and everything in it comes with `deploy.ps1`. `mesh-refresh.ps1` also restarts
the egress waypoint (it finds all Istio-managed gateways by label).

## Compose

No mesh, no egress gateway: the app calls `https://date.nager.at` directly, with
the JDK's default truststore.

## Next

- **NetworkPolicies for `istio-ingress`**: the ingress gateway is the only
  Istio namespace without them.
- **L7 rules on the inbound side**: a waypoint for `itsm` (e.g. only `GET` on
  `/realms/...` for Keycloak from the app). Note: traffic from the ingress
  gateway skips the destination waypoint unless the Service has the label
  `istio.io/ingress-use-waypoint=true`.
