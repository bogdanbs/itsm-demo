# AuthorizationPolicies for `itsm`

Before: every connection in `itsm` is mTLS (`ambient-mesh.md`), but the
identities aren't used. All three pods run as `sa/default`, and nothing checks
who is calling. The NetworkPolicies decide by label and IP address. Since
ambient, they only see port 15008, so they can't tell `:5432` from `:8787`
inside the tunnel.

After: each Deployment has its own service account and therefore its own
certificate identity. AuthorizationPolicies say which identity may reach which
port:

| target | allowed callers | ports |
|---|---|---|
| `postgres` | `sa/itsm-demo`, `sa/keycloak` | 5432 |
| `itsm-demo` | the gateway | 8080 (not 8787, the debug port) |
| `keycloak` | the gateway, `sa/itsm-demo` | 8080 (not 9000, the management port) |

Everything else is denied.

## How it works in ambient

```
 caller pod                                    target pod
 ┌──────────────┐   HBONE (mTLS, :15008)       ┌──────────────────────────┐
 │ app ─► :5432 │──────────────────────────────► ztunnel checks:          │
 └──────────────┘   client certificate =       │  - peer identity         │
                    spiffe://cluster.local/    │    (from the certificate)│
                    ns/itsm/sa/itsm-demo       │  - inner port (5432)     │
                                               │ allowed → postgres :5432 │
                                               │ denied  → connection     │
                                               │           closed         │
                                               └──────────────────────────┘
```

- The **target's** ztunnel enforces the policy, after the mTLS handshake. It
  knows the caller's identity from its certificate, and the real port from
  inside the tunnel.
- ztunnel works at **layer 4**. Policies may use `principals`, `namespaces`,
  `ipBlocks` and `ports`, but no HTTP fields (`paths`, `methods`, headers).
  Those need a waypoint proxy. An ALLOW rule with HTTP fields can't be checked
  by ztunnel, so it matches nothing: whatever it was meant to allow is denied.
- **Principals** are written without `spiffe://`:
  `cluster.local/ns/itsm/sa/itsm-demo`.
- **ALLOW semantics:** as soon as one ALLOW policy applies to a workload,
  everything it doesn't allow is denied. An empty policy (`spec: {}`) for the
  whole namespace is "allow nothing": the default for every workload, including
  future ones.
- **Not affected:** kubelet probes (source `169.254.7.127`, istio-cni lets them
  past ztunnel) and `kubectl port-forward` (enters the pod over loopback, not
  through ztunnel). Port-forward is controlled by RBAC (`pods/portforward`). The
  `itsm-developer` role doesn't have it.

NetworkPolicies vs. AuthorizationPolicies:

| | NetworkPolicy (Calico) | AuthorizationPolicy (ztunnel) |
|---|---|---|
| decides by | labels → IP addresses | certificate identity |
| sees ports | only 15008 between meshed pods | the real port inside the tunnel |
| a pod with a copied label | is let through | is denied (other service account) |
| non-mesh traffic (DNS, probes) | covered | not covered |

Both stay. They protect different layers.

## A0. Look at the current identities

```powershell
kubectl logs -n istio-system ds/ztunnel --since=30m |
  Select-String -Pattern 'src.identity="[^"]*"' -AllMatches |
  ForEach-Object { $_.Matches.Value } | Group-Object | Select-Object Count, Name
```

Expected: `ns/istio-ingress/sa/itsm-gateway-istio` (the gateway) and
`ns/itsm/sa/default`. That one identity belongs to all three `itsm` pods.

## A1. One service account per Deployment

Add a ServiceAccount to each of `k8s/10-postgres.yaml`, `20-app.yaml` and
`30-keycloak.yaml`, and reference it in the Deployment. Example for the app:

```yaml
apiVersion: v1
kind: ServiceAccount
metadata:
  name: itsm-demo
  namespace: itsm
automountServiceAccountToken: false
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: itsm-demo
  ...
spec:
  template:
    spec:
      serviceAccountName: itsm-demo
      automountServiceAccountToken: false   # stays
```

The same for `postgres` and `keycloak`. `automountServiceAccountToken: false` on
the ServiceAccount is the default for every pod that uses it. The setting in the
pod stays too, so the pod doesn't depend on it. The mesh identity doesn't need a
mounted token: istio-cni and ztunnel get the certificate for the pod from
istiod.

The pods get no RBAC permissions. A service account here is just a name for an
identity.

```powershell
kubectl apply -k k8s
kubectl get pods -n itsm -o custom-columns=NAME:.metadata.name,SA:.spec.serviceAccountName
```

The pod template changes, so all three Deployments roll out new pods. Postgres
uses `Recreate`, so the database is down for a few seconds. The app and Keycloak
reconnect by themselves.

Check A0 again after logging in to the app: you should now see `sa/itsm-demo`
as a caller (its init containers' connections are short). Postgres appears only
as a target, in `dst.identity`, as `sa/postgres`.

`sa/keycloak` may be missing: ztunnel logs a connection only when it **closes**,
and Keycloak's only outgoing connections are its pooled Postgres connections,
open since the pod started. Restarting Keycloak closes them, and they show up:

```powershell
kubectl rollout restart deploy/keycloak -n itsm
kubectl rollout status deploy/keycloak -n itsm
kubectl logs -n istio-system ds/ztunnel --since=5m | Select-String 'src.identity="[^"]*sa/keycloak"' | Select-Object -Last 2
```

Expected: `dst.hbone_addr=...:5432`, `dst.identity=".../sa/postgres"` and a
`duration` as long as the old pod ran.

## A2. Test pod: before the policies

A pod **in the mesh** with the `default` service account, which no workload uses
anymore. It needs a temporary hole in the NetworkPolicies. Note that only 15008
is needed: Calico can't see the inner port anyway.

```powershell
@'
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: authz-test-ingress, namespace: itsm }
spec:
  podSelector:
    matchExpressions:
      - { key: app, operator: In, values: [postgres, keycloak] }
  policyTypes: [Ingress]
  ingress:
    - from: [ { podSelector: { matchLabels: { run: authz-test } } } ]
      ports: [ { protocol: TCP, port: 15008 } ]
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: authz-test-egress, namespace: itsm }
spec:
  podSelector: { matchLabels: { run: authz-test } }
  policyTypes: [Egress]
  egress:
    - to:
        - podSelector:
            matchExpressions:
              - { key: app, operator: In, values: [postgres, keycloak] }
      ports: [ { protocol: TCP, port: 15008 } ]
    - to:
        - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: kube-system } }
          podSelector: { matchLabels: { k8s-app: kube-dns } }
      ports: [ { protocol: UDP, port: 53 }, { protocol: TCP, port: 53 } ]
'@ | kubectl apply -f -
```

The test runs three connections from one pod: Postgres, Keycloak's main port and
Keycloak's management port. The Service `keycloak` only has port 8080, so
`keycloak:9000` doesn't exist (ztunnel: `no healthy upstream`). 9000 is
reachable only through the pod IP, as the kubelet's probes use it. That's enough
for an attacker inside the cluster, so the test uses the pod IP too. It changes
when the pod restarts, so set `$test` again before every run:

```powershell
$kc = kubectl get pod -n itsm -l app=keycloak -o jsonpath='{.items[0].status.podIP}'
$test = 'pg_isready -h postgres -p 5432 -t 3; ' +
        'wget -q -O /dev/null -T 3 http://keycloak:8080/realms/itsm/.well-known/openid-configuration && echo "keycloak:8080 ok" || echo "keycloak:8080 FAILED"; ' +
        "wget -q -O /dev/null -T 3 http://${kc}:9000/health/ready && echo 'keycloak:9000 ok' || echo 'keycloak:9000 FAILED'"

kubectl run authz-test -n itsm --rm -it --restart=Never --image=postgres:16-alpine `
  --labels="run=authz-test" -- sh -c $test
```

Expected, without any AuthorizationPolicy: all three succeed
(`accepting connections`, `keycloak:8080 ok`, `keycloak:9000 ok`). A pod with
the wrong identity reaches everything, including the database and the
management port.

## A3. The policies

Add to `k8s/65-mesh.yaml` (already in `kustomization.yaml`):

```yaml
---
# Default for the namespace: allow nothing. Applies to every workload in itsm,
# also future ones, unless an ALLOW policy below matches.
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: allow-nothing
  namespace: itsm
spec: {}
---
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: postgres
  namespace: itsm
spec:
  selector:
    matchLabels: { app: postgres }
  action: ALLOW
  rules:
    - from:
        - source:
            principals:
              - cluster.local/ns/itsm/sa/itsm-demo
              - cluster.local/ns/itsm/sa/keycloak
      to:
        - operation: { ports: ["5432"] }
---
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: itsm-demo
  namespace: itsm
spec:
  selector:
    matchLabels: { app: itsm-demo }
  action: ALLOW
  rules:
    - from:
        - source:
            principals:
              - cluster.local/ns/istio-ingress/sa/itsm-gateway-istio
      to:
        - operation: { ports: ["8080"] }   # not 8787 (debug)
---
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: keycloak
  namespace: itsm
spec:
  selector:
    matchLabels: { app: keycloak }
  action: ALLOW
  rules:
    - from:
        - source:
            principals:
              - cluster.local/ns/istio-ingress/sa/itsm-gateway-istio
              - cluster.local/ns/itsm/sa/itsm-demo   # init container wait-keycloak
      to:
        - operation: { ports: ["8080"] }   # not 9000 (management, probes only)
```

Notes:

- `ports` is the target port in the pod (8080), not the Service port. Here they
  are the same.
- `itsm-gateway-istio` is the service account Istio creates for the Gateway
  `itsm-gateway` (`<gateway name>-istio`). Rename the Gateway and this principal
  changes too.
- The app's login goes through the gateway (`https://keycloak.itsm.test`), so
  Keycloak sees the gateway's identity there, not the app's. The app reaches
  Keycloak directly only in the init container `wait-keycloak`. In ambient,
  init containers already run with redirection and the pod's identity. That's
  why `sa/itsm-demo` → `keycloak:8080` is needed.
- Nobody calls Postgres's port from outside the pod except the two apps. Its
  probes are `exec`.

```powershell
kubectl apply -k k8s
kubectl get authorizationpolicy -n itsm
```

## A4. Test pod: after the policies

**Wrong identity** (`sa/default`), same command as in A2:

```powershell
kubectl run authz-test -n itsm --rm -it --restart=Never --image=postgres:16-alpine `
  --labels="run=authz-test" -- sh -c $test
```

Expected: `no response` and twice `FAILED`. The same pod and the same
NetworkPolicies as in A2. Only the identity check is new.

The target's ztunnel logs one line per denied connection, at level `error`,
with `direction="inbound"`. Filter for the message, not for the pod name: the
last lines with `authz-test` are only its shutdown messages.

```powershell
kubectl logs -n istio-system ds/ztunnel --since=5m | Select-String "policy rejection" | Select-Object -Last 3
```

Shortened:

```
error access connection complete src.workload="authz-test"
  src.identity="spiffe://cluster.local/ns/itsm/sa/default"
  dst.hbone_addr=10.244.x.x:5432 dst.identity="spiffe://cluster.local/ns/itsm/sa/postgres"
  direction="inbound" bytes_sent=0 bytes_recv=0 duration="0ms"
  error="connection closed due to policy rejection: allow policies exist, but none allowed"
```

`dst.hbone_addr` shows the inner port (5432, 8080, 9000): ztunnel decides by it,
although Calico only saw 15008.

**Borrowed identity:** the same pod, but running as `sa/itsm-demo`:

```powershell
kubectl run authz-test -n itsm --rm -it --restart=Never --image=postgres:16-alpine `
  --labels="run=authz-test" `
  --overrides='{"apiVersion":"v1","spec":{"serviceAccountName":"itsm-demo"}}' `
  -- sh -c $test
```

Expected: `accepting connections`, `keycloak:8080 ok`, `keycloak:9000 FAILED`.

- Postgres and Keycloak on 8080 are allowed: the identity counts, not the pod's
  name or labels.
- 9000 is denied, although the NetworkPolicy lets the tunnel through. The port
  rule works inside the tunnel.
- Whoever can create pods with a service account can take on its identity.
  That's why `create pods` in `itsm` belongs only to admins. The
  `itsm-developer` role from `security-setup.md` can't do it:
  `kubectl auth can-i create pods -n itsm --as=system:serviceaccount:itsm:itsm-developer`
  → `no`.

If `--overrides` fails with a JSON error, PowerShell mangled the quotes. Check
`$PSVersionTable.PSVersion` (7.3 or newer passes them unchanged).

Remove the temporary policies:

```powershell
kubectl delete networkpolicy authz-test-ingress authz-test-egress -n itsm
```

## A5. Check the app

- Login works, a ticket page opens, the websocket sends PINGs.
- The init container has to pass the new rule:

  ```powershell
  kubectl rollout restart deploy/itsm-demo -n itsm
  kubectl rollout status deploy/itsm-demo -n itsm
  ```

  If it hangs at `Init:`, look at `kubectl logs -n itsm <pod> -c wait-keycloak`
  and the ztunnel log.
- `kubectl get pods -n itsm`: all `1/1`, restarts not increasing. The probes
  are unaffected (`169.254.7.127` bypasses ztunnel).
- The debug port still works through `kubectl port-forward deploy/itsm-demo 8787:8787 -n itsm`:
  port-forward doesn't go through ztunnel.

## Rebuild

Nothing new to install. The ServiceAccounts and policies come with
`deploy.ps1`. As with the PeerAuthentication, Istio must be installed before the
first deploy (the AuthorizationPolicy CRD).

## Compose

Nothing changes: no mesh, no identities in Compose.

## Next

- **Egress gateway** together with the NetworkPolicies: a defined exit point
  for traffic leaving the cluster, with its own identity and policies.
- **Waypoint proxy** (optional): L7 rules such as "only `GET` on `/realms/...`"
  or JWT checks. That needs a waypoint per namespace or service, an Envoy that
  ztunnel routes traffic through.
