# Mesh observability: Prometheus and Kiali

Before: the mesh does a lot (mTLS between all pods, identity-based policies,
an egress waypoint, L7 rules at the gateway), but you only see it piece by
piece: a ztunnel log line here, a `pilot-agent request GET stats` there.

After:

- **Prometheus** collects the metrics that ztunnel, the gateway, the waypoint
  and istiod already expose;
- **Kiali** draws them as a graph: who talks to whom, over mTLS or not, with
  which response codes, and checks the Istio configuration for mistakes.

Both are Istio's sample addons, in the version that matches the installed
Istio (`C:\Tools\istio\samples\addons`, 1.32.2). They run in `istio-system`,
like Istio itself, and are only reachable through a port-forward.

Where the metrics come from in ambient mode:

| Source | Layer | Metrics | Seen for |
|---|---|---|---|
| ztunnel (per node) | L4 | `istio_tcp_*` (connections, bytes) | every connection between meshed pods: app → Postgres, Keycloak → Postgres, backup → Postgres, gateway → app |
| ingress gateway | L7 | `istio_requests_total` (and bytes, duration) | every HTTP request from outside |
| egress waypoint | L7 | `istio_requests_total` | the app's calls to `date.nager.at` |
| istiod | control plane | `pilot_*` | configuration pushes, connected proxies |

There's no L7 metric for app → Postgres: ztunnel only sees TCP. That's what a
waypoint in `itsm` would add (`gateway-l7-policies.md`), and for Postgres it
wouldn't help anyway (not HTTP).

## O0. Current state

```powershell
kubectl get pods -n istio-system
kubectl get pod -n istio-ingress -l gateway.networking.k8s.io/gateway-name=itsm-gateway -o jsonpath='{.items[0].metadata.annotations}'
```

Expected: only `istiod`, `istio-cni-node-*` and `ztunnel-*`. The gateway pod
already has `prometheus.io/scrape: "true"`, `prometheus.io/port: "15020"`,
`prometheus.io/path: /stats/prometheus`; the waypoint and ztunnel too. The
sample Prometheus scrapes every pod with these annotations.

## O1. NetworkPolicies: let Prometheus scrape the gateways

`istio-ingress` and `istio-egress` deny everything except what's listed
(`ingress-network-policies.md`, `egress-gateway.md`). The metrics port 15020
isn't listed. `istio-system` has no NetworkPolicies, so ztunnel and istiod
need nothing.

In `k8s/40-gateway.yaml`, policy `itsm-gateway`, a second `ingress` rule:

```yaml
    - from:                                 # Prometheus: metrics
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: istio-system }
          podSelector:
            matchLabels: { app.kubernetes.io/name: prometheus }
      ports:
        - { protocol: TCP, port: 15020 }
```

In `k8s/70-egress.yaml`, policy `waypoint`, the same as a second `ingress`
rule.

- Only Prometheus, only 15020. The first rule of `itsm-gateway` (80/443 from
  anywhere) stays as it is.
- `itsm` needs nothing: the app pods have no sidecar and no scrape
  annotations; their traffic is measured by ztunnel.

```powershell
kubectl apply -k k8s
```

## O2. Install Prometheus and Kiali

```powershell
kubectl apply -f C:\Tools\istio\samples\addons\prometheus.yaml
kubectl apply -f C:\Tools\istio\samples\addons\kiali.yaml
kubectl rollout status deploy/prometheus deploy/kiali -n istio-system
```

- **Not in the kustomization**: like Istio itself, they're cluster
  infrastructure, installed from the Istio release (same version, so Kiali
  understands this Istio). Read them before applying: the Prometheus one is a
  ClusterRole that may read pods, services and nodes of all namespaces; the
  Kiali one may read (not change) Istio configuration and Kubernetes objects
  of all namespaces.
- **Kiali without login** (`auth: strategy: anonymous` in its ConfigMap): fine
  as long as only a port-forward reaches it. Never give it an HTTPRoute
  through the gateway.
- **Prometheus keeps data in an `emptyDir`**: a restart of its pod starts from
  zero. For a learning cluster that's enough.
- `istio-system` has no Pod Security labels (`pod-security.md` P3), so the
  sample manifests are accepted as they are.

## O3. Prometheus: the raw numbers

```powershell
istioctl dashboard prometheus
```

Opens `http://localhost:9090` (a port-forward; Ctrl+C ends it). First
**Status → Targets**: the `kubernetes-pods` job should list ztunnel, the
ingress gateway and the waypoint as `UP`. A target `DOWN` with `context deadline
exceeded` is a NetworkPolicy (O1).

Generate some traffic: log in to the app, open a ticket, do a holiday lookup,
then wait a minute (scrape interval). Then these queries in **Query**:

**L7 at the gateways: requests per caller, service and status:**

```
sum by (reporter, source_workload, destination_service_name, response_code) (istio_requests_total)
```

- `reporter="source"`, `source_workload="itsm-gateway-istio"`: the ingress
  gateway reports as the *source* of the requests it forwards, to `itsm-demo`
  and `keycloak`. That includes the app's own OIDC calls (it reaches Keycloak
  through the gateway). The browser itself has no workload name.
  `destination_service_name="unknown"` with `301`: the HTTP → HTTPS redirect,
  which goes to no service.
- `reporter="waypoint"`: `itsm-demo` → `date.nager.at`.

**L4 in the mesh: connections between workloads, with mTLS:**

```
sum by (source_workload, destination_workload, connection_security_policy) (istio_tcp_connections_opened_total{reporter="destination"})
```

Expected: `itsm-demo` → `postgres`, `keycloak` → `postgres`,
`itsm-gateway-istio` → `itsm-demo`/`keycloak`, `postgres-backup` → `postgres`
(after a backup run), all with `connection_security_policy="mutual_tls"`. The
same picture as the AuthorizationPolicies in `65-mesh.yaml`, now measured.

- `itsm-demo` → `keycloak`: the `wait-keycloak` init container, at pod start.
- A Job started by hand shows up under its own name (e.g.
  `app-role-backup-check` from `postgres-app-role.md`), the CronJob's runs as
  `postgres-backup`.
- `reporter="destination"`: counted by the receiving ztunnel. Without the
  filter you also see the sending side (`reporter="source"`), including
  `itsm-demo` → `itsm-gateway-istio` with `connection_security_policy="unknown"`:
  the app's HTTPS calls to the gateway. The gateway is not in the mesh, so
  ztunnel passes that connection through without mTLS (the TLS is the app's
  own, to `keycloak.itsm.test`).

**Denied requests:**

```powershell
curl.exe -sk -o NUL https://keycloak.itsm.test/admin/master/console/
kubectl exec -n itsm deploy/itsm-demo -c wildfly -- curl -s -o /dev/null http://date.nager.at/api/v3/AvailableCountries
```

```
sum by (reporter, destination_service_name, response_code, response_flags) (istio_requests_total{response_code="403"})
```

Expected (after the next scrape): one line from the gateway (`keycloak`), one
from the waypoint (`date.nager.at`). The policy denials of
`gateway-l7-policies.md` and `egress-gateway.md` E4, as numbers.

## O4. Kiali: the graph

```powershell
istioctl dashboard kiali
```

Opens `http://localhost:20001`. With some traffic of the last minutes:

- **Traffic Graph**: select the namespaces `itsm`, `istio-ingress`,
  `istio-egress`. Display → enable **Security** (lock icons on mTLS edges),
  **Traffic Animation** if you like. Expected edges:
  - the ingress gateway → `itsm-demo`, `keycloak` (HTTP, from the gateway's
    L7 metrics);
  - `itsm-demo`, `keycloak`, `postgres-backup` → `postgres` (TCP, from
    ztunnel), with locks;
  - `itsm-demo` → the waypoint → `date.nager.at` (a ServiceEntry, shown as an
    external service).
  Edges with 4xx/5xx turn orange or red: try the denied requests from O3.
- **Mesh** (left menu): the control plane, ztunnel, and both gateways with
  their role.
- **Workloads → itsm-demo**: marked as ambient; the tabs show its inbound and
  outbound traffic and its identity (`sa/itsm-demo`).
- **Istio Config**: every PeerAuthentication, AuthorizationPolicy, ServiceEntry,
  DestinationRule, Gateway and HTTPRoute, with Kiali's validation. A warning
  or error here is worth reading: e.g. a policy whose `selector` matches no
  workload, or a principal that doesn't exist.

Kiali builds the graph from Prometheus. No traffic in the selected time range,
no edges: widen the range (top right) or click through the app again.

## O5. Check

- Prometheus targets: ztunnel, gateway, waypoint, istiod `UP`.
- The L4 query shows only `mutual_tls`.
- The 403 query shows the two denials.
- Kiali's graph matches the table in `authorization-policies.md`: no edge that
  the policies don't allow.
- `scripts/mesh-refresh.ps1` still works: it restarts ztunnel and the
  gateways; their metrics start again from zero, Prometheus keeps the history
  it has.

## Rebuild

After `istioctl install` (`gateway-api.md` G0), O2 again: the addons are not
part of `deploy.ps1`. The NetworkPolicy rules from O1 come with it.

## Compose

Not applicable: no mesh in Compose.

## Next

- **Grafana** (`samples/addons/grafana.yaml`): Istio's ready-made dashboards
  (mesh, workload, ztunnel, control plane) on the same Prometheus.
- **Alerts**: e.g. a rule on a rising 403 rate at the gateway (someone probing
  `/admin`), or on `postgres-backup` jobs failing.
- **Access logs of the ingress gateway**, like the egress one
  (`egress-gateway.md` E6), for the individual requests behind the numbers.
