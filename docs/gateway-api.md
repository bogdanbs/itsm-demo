# Gateway API with Istio instead of Ingress

Before: the minikube `ingress` addon (ingress-nginx) routes `itsm.itsm.test` and
`keycloak.itsm.test` to the two Services, defined by the Ingress in
`k8s/40-ingress.yaml`. `minikube tunnel` exposes the controller on 127.0.0.1.

Why change: the Ingress API is frozen (stable, no new features), and the
ingress-nginx controller has been retired (best-effort maintenance ended in March
2026: no more releases or security fixes). Kubernetes recommends Gateway API.

After: Istio is installed in ambient mode and acts as the Gateway API
implementation. The `itsm` namespace is **not** in the mesh yet: in this step
Istio is only the gateway. Mesh (mTLS between pods), AuthorizationPolicies and
egress come later as separate steps, as does TLS at the gateway.

## The model: who owns what

Gateway API splits what an Ingress did into roles:

| Resource | Owner (in a real organization) | Here |
|---|---|---|
| `GatewayClass` | the infrastructure provider: which implementation | `istio`, created by the Istio install |
| `Gateway` | the platform team: an entry point, its ports, hostnames, TLS, and which namespaces may attach routes | `itsm-gateway` in namespace `istio-ingress` |
| `HTTPRoute` | the application team: which host/path goes to which Service | in namespace `itsm`, next to the app |

The Gateway lives in its own namespace on purpose: the app namespace can attach
routes to it but cannot change it. Istio creates a Deployment and a Service for
each Gateway (automated deployment), named `<gateway>-<gatewayclass>`, here
`itsm-gateway-istio`.

Target picture:

```
browser → 127.0.0.1:80 (minikube tunnel)
        → Service itsm-gateway-istio (LoadBalancer, ns istio-ingress)
        → Envoy pod (ns istio-ingress)
        → HTTPRoute itsm-demo / keycloak (ns itsm) → Service → pod

app pod → keycloak.itsm.test (OIDC, server to server)
        → CoreDNS rewrite → Service itsm-gateway-istio → Envoy pod → keycloak
```

The order below runs the Gateway **next to** the existing Ingress first (G1–G4),
and only then switches over (G5). If something doesn't work, the Ingress still
does.

## G0. Install the Gateway API CRDs and Istio

Gateway API is not built into Kubernetes: its resources come as CRDs.

```powershell
kubectl apply --server-side -f https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.7.0/standard-install.yaml
kubectl get crd | Select-String gateway.networking
```

- `--server-side`: the CRDs are too large for the annotation that client-side
  apply stores.
- `standard-install` contains the stable resources (`GatewayClass`, `Gateway`,
  `HTTPRoute`, `GRPCRoute`, `ReferenceGrant`). Istio's getting-started uses
  `experimental-install`, which adds alpha resources such as `TCPRoute`/`TLSRoute`;
  not needed here.

`istioctl` for Windows: download `istioctl-1.32.2-win.zip` from the Istio GitHub
releases (https://github.com/istio/istio/releases), unpack `istioctl.exe` to
e.g. `C:\Tools\istio\` and add that to `PATH` (like `minikube.exe`).

```powershell
istioctl version          # client 1.32.2, "no running Istio pods" is fine
istioctl x precheck       # checks the cluster before installing
istioctl install --set profile=ambient --skip-confirmation
```

- `profile=ambient`: istiod (control plane, also the Gateway API controller),
  `istio-cni` (a DaemonSet that **chains** onto Calico; Calico stays the
  primary CNI) and `ztunnel` (the per-node proxy for the mesh later). The ambient
  profile installs no gateway: Istio creates one per `Gateway` resource.
- Not `global.platform=minikube`: that sets the Docker runtime's netns path (`/var/run/docker/netns`); this cluster runs containerd, which uses the default `/var/run/netns`. Wrong path: pods in the mesh hang in `ContainerCreating` with `failed to Statfs /host/var/run/netns/...`.

Check:

```powershell
kubectl get pods -n istio-system          # istiod, istio-cni-node-*, ztunnel-*: all Running
kubectl get gatewayclass                  # istio, istio-remote, istio-waypoint: ACCEPTED True
kubectl get pods -n kube-system -l k8s-app=calico-node   # still 1/1
kubectl get pods -n itsm                  # unchanged: nothing restarted
```

Nothing in `itsm` changes yet: a namespace only joins the mesh with the label
`istio.io/dataplane-mode=ambient`, which comes in a later step.

## G1. Gateway and HTTPRoutes

New file `k8s/40-gateway.yaml`, added to `kustomization.yaml` next to
`40-ingress.yaml` (which stays until G5):

```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: istio-ingress
---
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: itsm-gateway
  namespace: istio-ingress
spec:
  gatewayClassName: istio
  listeners:
    - name: http
      protocol: HTTP
      port: 80
      hostname: "*.itsm.test"
      allowedRoutes:
        namespaces:
          from: Selector
          selector:
            matchLabels: { kubernetes.io/metadata.name: itsm }
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: itsm-demo
  namespace: itsm
spec:
  parentRefs:
    - name: itsm-gateway
      namespace: istio-ingress
  hostnames: [itsm.itsm.test]
  rules:
    - backendRefs:
        - name: itsm-demo
          port: 8080
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: keycloak
  namespace: itsm
spec:
  parentRefs:
    - name: itsm-gateway
      namespace: istio-ingress
  hostnames: [keycloak.itsm.test]
  rules:
    - backendRefs:
        - name: keycloak
          port: 8080
```

- `allowedRoutes`: only routes from namespace `itsm` may attach. Default is
  `Same` (only the Gateway's own namespace), so without this the routes would be
  rejected.
- `hostname: "*.itsm.test"` on the listener limits which hostnames routes may
  claim; the routes pick the exact name.
- A rule without `matches` matches every path (`PathPrefix /`), like the
  Ingress's `path: /`.
- The route sits in the same namespace as the Services, so no `ReferenceGrant`
  is needed. (A route pointing to a Service in another namespace would need one
  there, as that namespace's consent.)

**The two nginx annotations** (`proxy-read-timeout`/`proxy-send-timeout: 3600`)
have no direct equivalent and are left out. They were for the websocket. Envoy
handles websocket upgrades by default, and an HTTPRoute has no route timeout
unless `timeouts` is set. Whether an idle websocket survives is a check in G5.

Apply with `kubectl apply -k k8s` (the images in `kustomization.yaml` are the
current ones, so this doesn't need `deploy.ps1` and restarts nothing):

```powershell
kubectl apply -k k8s
kubectl get gateway -n istio-ingress          # ACCEPTED True; PROGRAMMED see below
kubectl get httproute -n itsm                 # hostnames listed
kubectl describe httproute -n itsm itsm-demo  # Status → Parents: Accepted True, ResolvedRefs True
kubectl get deploy,svc -n istio-ingress
kubectl get pods -n istio-ingress --show-labels
```

Note from the output, for the next steps:

- the Service `itsm-gateway-istio`: type `LoadBalancer`, ports 80 and 15021
  (Envoy's health port). With the tunnel running it gets EXTERNAL-IP
  `127.0.0.1` right away, like ingress-nginx's Service. Until a Service has an
  address, the Gateway shows `PROGRAMMED False` (reason `AddressNotAssigned`);
  the routing works regardless.
- the pod labels: `gateway.networking.k8s.io/gateway-name=itsm-gateway` is the one
  the NetworkPolicies select on. `istio.io/dataplane-mode=none`: the gateway pod
  itself is outside the mesh.
- the pod's ports: `kubectl get pods -n istio-ingress -o jsonpath='{.items[0].spec.containers[0].ports}{"\n"}{.items[0].spec.securityContext}'`.
  The list shows 15020, 15021, 15090, but not 80. Envoy listens on 80 anyway:
  the `ports` list is informational, and the pod's sysctl
  `net.ipv4.ip_unprivileged_port_start=0` lets the non-root process bind it.
  So the policies use the number `80`, not a port name.

## G2. NetworkPolicies: let the gateway in

The `itsm` namespace denies all ingress by default, so the gateway's requests to
the app and Keycloak are blocked until the policies name it. Add the gateway pods
as a **second** source in `itsm-demo-from-ingress` and
`keycloak-from-ingress-and-app` (the ingress-nginx entry stays until G5):

```yaml
  ingress:
    - from:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: ingress-nginx }
          podSelector:
            matchLabels: { app.kubernetes.io/name: ingress-nginx }
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: istio-ingress }
          podSelector:
            matchLabels: { gateway.networking.k8s.io/gateway-name: itsm-gateway }
```

(For Keycloak, the existing `podSelector: app: itsm-demo` entry stays as a third
source.) Same AND inside one entry as before: namespace `istio-ingress` **and**
the gateway's pods, not every pod there.

The gateway namespace has no default-deny of its own in this step. That would be
a good exercise later: it needs ingress on 80 from anywhere, egress to the two
backends, to DNS and to istiod (`istio-system`, port 15012, from which Envoy
gets its configuration).

## G3. Test the gateway next to the Ingress

Both Services are LoadBalancers on port 80 and both get `127.0.0.1` from
`minikube tunnel`, but only one can own the port on Windows: the one that was
there first, ingress-nginx. Check:
`curl.exe -s -H "Host: other.itsm.test" http://127.0.0.1/` returns nginx's 404
page. So the browser keeps using the Ingress, the tunnel can keep running, and
the gateway is tested through a port-forward. The port-forward ends inside the
Envoy pod; from there on the traffic takes the real path through the
NetworkPolicies.

```powershell
kubectl port-forward -n istio-ingress svc/itsm-gateway-istio 18081:80
```

In a second terminal:

```powershell
curl.exe -s -H "Host: keycloak.itsm.test" http://localhost:18081/realms/itsm
curl.exe -s -i -H "Host: itsm.itsm.test" http://localhost:18081/itsm-demo/ | Select-Object -First 5
curl.exe -s -i -H "Host: other.itsm.test" http://localhost:18081/ | Select-Object -First 5
```

Expected:

- the realm JSON: `{"realm":"itsm","public_key":...,"token-service":"http://keycloak.itsm.test/..."}`
  (Keycloak through the gateway),
- `HTTP/1.1 200 OK` with a `JSESSIONID` cookie whose suffix is the app pod's
  name (WildFly through the gateway; the start page is public, the login
  redirect only comes on protected pages),
- `HTTP/1.1 404 Not Found` with `server: istio-envoy` and an empty body for a
  hostname no route claims: Envoy answers itself. Compare with the same request
  to `http://127.0.0.1/`, which nginx answers with its HTML 404 page.

If you get `503` instead: Envoy reached no backend; check the policies from G2
(`kubectl describe networkpolicy -n itsm`) and the pod labels from G1.

## G4. The app's way to keycloak.itsm.test

The app talks to Keycloak under its public name (`OIDC_PROVIDER_URL`), because
the token's issuer must match. Today `hostAliases` in `20-app.yaml` maps that
name to the minikube node IP `192.168.49.2`, where ingress-nginx listens on a
hostPort. The Istio gateway has no hostPort, so that path ends with the addon.

Instead, let the cluster DNS answer `keycloak.itsm.test` with the gateway's
Service. CoreDNS's `rewrite` plugin does that; its configuration is the
ConfigMap `coredns` in `kube-system`:

```powershell
kubectl edit configmap coredns -n kube-system
```

Add one line inside the `.:53 {` block, before `kubernetes cluster.local ...`:

```
        rewrite name exact keycloak.itsm.test itsm-gateway-istio.istio-ingress.svc.cluster.local
```

```powershell
kubectl rollout restart deploy/coredns -n kube-system
kubectl rollout status deploy/coredns -n kube-system
```

Check from a throwaway pod with the app's label (so it is subject to the app's
egress policies, as in `network-policies.md` N5):

```powershell
kubectl run dnscheck -n itsm --rm -it --restart=Never --image=busybox:1.36 --labels=app=itsm-demo -- nslookup keycloak.itsm.test
```

Expected: the name `keycloak.itsm.test` with the ClusterIP of
`itsm-gateway-istio` (`kubectl get svc -n istio-ingress`). The rewrite is
reversed in the answer, so the client sees the name it asked for.

Then, in the manifests:

- `20-app.yaml`: remove `hostAliases`.
- `60-network-policies.yaml`, `itsm-demo-egress`: add the gateway pods as a
  target on port 80 (the ingress-nginx rule stays until G5):

  ```yaml
      - to:
          - namespaceSelector:
              matchLabels: { kubernetes.io/metadata.name: istio-ingress }
            podSelector:
              matchLabels: { gateway.networking.k8s.io/gateway-name: itsm-gateway }
        ports:
          - { protocol: TCP, port: 80 }
  ```

  Port 80 is the pod's port: the policy sees the destination after kube-proxy's
  DNAT from the ClusterIP to the pod (`network-policies.md`).

Deploy (`deploy.ps1`, the app pod must restart to lose the `hostAliases`), then
check the path from the same kind of test pod:

```powershell
kubectl run oidccheck -n itsm --rm -it --restart=Never --image=busybox:1.36 --labels=app=itsm-demo -- wget -qO- http://keycloak.itsm.test/realms/itsm
```

Expected: the realm JSON. And in the app itself:

```powershell
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- getent hosts keycloak.itsm.test   # ClusterIP of itsm-gateway-istio
kubectl logs -n itsm deploy/itsm-demo -c wildfly | Select-String ELY23004
```

`ELY23004: Loaded OpenID provider metadata from 'http://keycloak.itsm.test/...'`
appears on the first request that needs a login. Without `hostAliases` the only
way to that name is the CoreDNS rewrite and the gateway, so that line is the
proof. (Istio's gateway has no access log by default; it can be turned on with
Istio's `Telemetry` resource, a topic for the mesh steps.)

**This change lives outside the repo.** The CoreDNS ConfigMap belongs to the
cluster; a rebuild loses it (see "Rebuild" below). Check after the next
`minikube stop`/`start` that the line is still there:
`kubectl get configmap coredns -n kube-system -o yaml | Select-String rewrite`.

## G5. Switch over

1. Turn off the old controller and remove the Ingress:

   ```powershell
   minikube addons disable ingress
   kubectl delete ingress itsm-ingress -n itsm
   ```

   `kubectl apply -k` never deletes what's no longer in the kustomization,
   hence the explicit delete.
2. In the repo: delete `k8s/40-ingress.yaml` and its line in
   `kustomization.yaml`; remove the ingress-nginx entries from
   `itsm-demo-from-ingress`, `keycloak-from-ingress-and-app` and
   `itsm-demo-egress`. Consider renaming the first two (e.g.
   `itsm-demo-from-gateway`, `keycloak-from-gateway-and-app`): with a new name,
   the old policy has to be deleted by hand (`kubectl delete networkpolicy ...`),
   same reason as above.
3. `kubectl apply -k k8s`, stop the port-forward, restart `minikube tunnel`
   (Ctrl+C and start again in the admin terminal) so it binds port 80 for the
   gateway now that nginx's Service is gone.

Check:

```powershell
kubectl get svc -n istio-ingress itsm-gateway-istio     # EXTERNAL-IP 127.0.0.1
kubectl get ns ingress-nginx                            # NotFound (or Terminating)
```

In the browser (hosts entries unchanged, still 127.0.0.1):

- `http://itsm.itsm.test/itsm-demo/`: login via Keycloak, tickets, logout.
- `http://keycloak.itsm.test/admin/`: admin console.
- No `HTTPS required` from Keycloak: the realm's `sslRequired: external`
  accepts HTTP from private addresses, and Envoy passes the client address in
  `X-Forwarded-For`, which Keycloak reads (`--proxy-headers=xforwarded`).
- The websocket: it exists only on a ticket's details page
  (`ticket-details.xhtml`, `<f:websocket channel="ticketEditChannel">`). Open dev
  tools (Network, filter WS) **before** opening a ticket, otherwise the
  connection isn't listed. Expected: a request to
  `/itsm-demo/jakarta.faces.push/ticketEditChannel?...` with status
  `101 Switching Protocols`, and in its messages a `PING` from the server every
  30 seconds (`WebsocketHeartbeat`). Leave it for more than 5 minutes: the PINGs
  keep coming and the connection stays open. The heartbeat also means the
  connection is never idle for long, so idle timeouts (Envoy's or WildFly's)
  don't apply. If it closes after a fixed time anyway, note the time.

Rollback, if needed: `minikube addons enable ingress`, restore the files with
git, `kubectl apply -k k8s`, put `hostAliases` back.

## Rebuild

For a cluster rebuild (`network-policies.md` N0b) the order is now:

1. `minikube start ...` as before, but **without** `minikube addons enable ingress`.
2. G0: Gateway API CRDs, then `istioctl install ...`.
3. G4's CoreDNS line.
4. Secrets, `deploy.ps1`, `minikube tunnel`.

## Compose

Nothing changes: Compose publishes the ports directly (`localhost:8090`, ...),
there is no ingress there.

## Next

- TLS: an HTTPS listener on the Gateway (certificate as a Secret in
  `istio-ingress`), then Keycloak's `hostname` to `https://...` and the
  warnings about the insecure context go away.
- Mesh: label `itsm` with `istio.io/dataplane-mode=ambient`. The NetworkPolicies
  then need port 15008 (HBONE, the tunnel ztunnel uses between pods) and the
  kubelet probes arrive from `169.254.7.127`.
