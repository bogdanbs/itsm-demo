# Ambient mesh for `itsm`

Before: TLS ends at the Gateway. Behind it, everything is plaintext: the gateway
to the app and Keycloak, the app to Keycloak, both to Postgres (the database
password included). Someone on the node or with a packet capture in the pod
network can read it. Pods also have no identity: NetworkPolicies trust IP
addresses and labels.

After: every connection between pods in `itsm` is mutual TLS. Each pod
gets a certificate for its service account (SPIFFE ID
`spiffe://cluster.local/ns/itsm/sa/<sa>`), issued and rotated by istiod. The app
code and the manifests' containers stay unchanged.

## How ambient works

```
 node
 ┌──────────────────────────────────────────────────────────────────┐
 │ ztunnel (DaemonSet, one per node)                                │
 │   opens sockets inside every ambient pod's network namespace     │
 │                                                                  │
 │  itsm-demo pod                         postgres pod              │
 │  ┌─────────────────────┐               ┌─────────────────────┐   │
 │  │ WildFly ──► :5432   │               │ :5432 ◄── postgres  │   │
 │  │   └─ redirected to  │   HBONE       │   ▲                 │   │
 │  │      ztunnel ───────┼──────────────►┼─ :15008 (ztunnel)   │   │
 │  └─────────────────────┘ mTLS, port    └─────────────────────┘   │
 │                          15008                                   │
 └──────────────────────────────────────────────────────────────────┘
```

- **istio-cni** sets up redirection rules inside each pod's network namespace
  when the pod (or its namespace) has the label `istio.io/dataplane-mode=ambient`.
- **ztunnel** catches outgoing connections, wraps them in mTLS and sends them
  to port **15008** of the target pod. This tunnel is called HBONE: HTTP CONNECT
  over mTLS. On the other side, ztunnel unwraps the connection and passes it to
  the real port (5432).
- There are **no sidecars**: no extra container, no restart required. This is the
  difference from Istio's sidecar mode.
- Layer 4 only. HTTP-aware features (retries, header-based authorization) need a
  *waypoint* proxy. We don't need one yet.

What this means for the NetworkPolicies, which Calico still enforces on the
pod's network interface:

1. **Pod to pod goes to port 15008.** Calico sees `app → postgres:15008`, not
   `:5432`. Every rule between meshed pods needs 15008 next to the app port, both
   in the receiver's ingress rule and in the sender's egress rule.
2. **Kubelet probes come from `169.254.7.127`.** istio-cni rewrites the source
   address of the kubelet's probes so that ztunnel can recognize them and let
   them through without mTLS. Today Calico lets traffic from the node into its
   pods anyway, which is why the probes work despite `default-deny-ingress`. After
   the rewrite, the source is no longer the node's address, so it needs its own rule.
3. **15008 hides the inner port.** Once 15008 is open, the policy can no longer
   tell `:8080` from `:8787` (WildFly's debug port) inside the tunnel. Restricting
   ports and callers by identity becomes the job of AuthorizationPolicies, the
   next roadmap step.

The gateway (`itsm-gateway-istio` in `istio-ingress`) is not ambient itself: its
pod has `istio.io/dataplane-mode=none`, because it's an Envoy that already speaks
mTLS. When it forwards to an ambient pod, it sends HBONE directly to port 15008.
That's why the ingress rules from the gateway also need 15008. M4 checks this.
The other direction, the app calling `https://keycloak.itsm.test` through the
gateway, still goes to the gateway's port 443. The target is not ambient, so
ztunnel passes the connection through unchanged.

## M0. Look at the current state

```powershell
istioctl ztunnel-config workloads | Select-String "NAMESPACE|itsm"
```

Expected: the three `itsm` pods with `PROTOCOL` `TCP`. ztunnel knows them but
doesn't tunnel their traffic. The gateway pod in `istio-ingress` shows `TCP` too.

All three Deployments use the namespace's `default` service account (none sets
`serviceAccountName`). For mTLS that's fine. For AuthorizationPolicies they'll
need one each, so they can be told apart (next step).

## M1. NetworkPolicies first

Change the policies **before** enrolling the namespace. The additional rules
don't hurt as long as nothing uses 15008. If you go the other way round, the
probes fail, the app becomes unready, and after three failed liveness probes
WildFly is restarted in a loop.

In `k8s/60-network-policies.yaml`, use port numbers, not names. 15008 isn't a
container port, so it has no name. A named port (`http`) only works for ports
the pod declares.

**Ingress: add 15008** to the three existing ingress policies:

```yaml
# postgres-from-app-and-keycloak
      ports:
        - { protocol: TCP, port: 5432 }
        - { protocol: TCP, port: 15008 }   # HBONE from ztunnel
```

```yaml
# itsm-demo-from-gateway, and the same in keycloak-from-gateway-and-app
      ports:
        - { protocol: TCP, port: http }
        - { protocol: TCP, port: 15008 }   # HBONE (gateway and ambient callers)
```

**Egress: add 15008** to the rules between meshed pods. The rule to the gateway
(443) stays as it is:

```yaml
# itsm-demo-egress
    - to:
        - podSelector: { matchLabels: { app: postgres } }
      ports:
        - { protocol: TCP, port: 5432 }
        - { protocol: TCP, port: 15008 }
    - to:
        - podSelector: { matchLabels: { app: keycloak } }
      ports:
        - { protocol: TCP, port: 8080 }
        - { protocol: TCP, port: 15008 }
```

```yaml
# keycloak-egress
    - to:
        - podSelector: { matchLabels: { app: postgres } }
      ports:
        - { protocol: TCP, port: 5432 }
        - { protocol: TCP, port: 15008 }
```

**Probes: a new policy.** Postgres probes with `exec` (no network), so this
policy only covers the app (8080) and Keycloak's management port (9000):

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: kubelet-probes
  namespace: itsm
spec:
  podSelector:
    matchExpressions:
      - { key: app, operator: In, values: [itsm-demo, keycloak] }
  policyTypes: [Ingress]
  ingress:
    - from:
        - ipBlock: { cidr: 169.254.7.127/32 }   # kubelet probes, rewritten by istio-cni
      ports:
        - { protocol: TCP, port: 8080 }
        - { protocol: TCP, port: 9000 }
```

Apply with `deploy.ps1` or `kubectl apply -k k8s`. Nothing changes yet: all
pods stay `Running` and `Ready`, and the app keeps working.

## M2. Enroll the namespace

In `k8s/00-namespace.yaml`:

```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: itsm
  labels:
    istio.io/dataplane-mode: ambient
```

```powershell
kubectl apply -k k8s
istioctl ztunnel-config workloads | Select-String "NAMESPACE|itsm"
```

Expected: `PROTOCOL` `HBONE` for the three `itsm` pods, right away and without a
restart. The pods' container count stays `1/1`.

**Existing connections stay as they were.** Redirection applies to new
connections. WildFly's datasource pool and Keycloak's keep their Postgres
connections open for a long time, so these stay plaintext until they are
replaced. Restart both to have everything in the mesh:

```powershell
kubectl rollout restart deploy/keycloak deploy/itsm-demo -n itsm
kubectl rollout status deploy/keycloak -n itsm
kubectl rollout status deploy/itsm-demo -n itsm
```

The pods must become `Ready`. If they hang at `0/1`, check the probe policy from M1:

```powershell
kubectl get events -n itsm --field-selector reason=Unhealthy
```

## M3. Check: who talks to whom, with which identity

ztunnel logs one line per finished connection:

```powershell
kubectl logs -n istio-system ds/ztunnel --since=5m | Select-String "itsm" | Select-Object -Last 20
```

Open the app, log in and open a ticket. Then look for lines like these
(shortened):

```
access connection complete src.addr=10.244.x.x:41234 src.workload=itsm-demo-... src.namespace=itsm
  src.identity="spiffe://cluster.local/ns/itsm/sa/default"
  dst.addr=10.244.y.y:15008 dst.hbone_addr=10.244.y.y:5432 dst.service=postgres.itsm.svc.cluster.local
  dst.workload=postgres-... dst.identity="spiffe://cluster.local/ns/itsm/sa/default" direction="outbound" ...
```

- `dst.addr ...:15008` and `dst.hbone_addr ...:5432`: the tunnel, and the port
  inside it.
- `src.identity` / `dst.identity`: the peers' certificate identities. All three
  are `sa/default` for now.
- From the gateway: `src.identity` is
  `.../ns/istio-ingress/sa/itsm-gateway-istio` and the target is the app's
  `:8080`. That shows the gateway sends HBONE.

Functional checks, as in `tls-gateway.md` T7:

- Login works (the app reaches Keycloak through the gateway; WildFly logs
  `ELY23004` with no errors).
- A ticket page opens; the websocket (`wss://`, 101) sends PINGs.
- `kubectl get pods -n itsm`: all `1/1 Running`, restarts not increasing.

## M4. STRICT: no more plaintext

So far ztunnel *offers* mTLS, but it still accepts plaintext from callers outside
the mesh (PERMISSIVE mode). The NetworkPolicies block such callers today. One
policy that's too broad, though, and the database is reachable in plaintext
again. A PeerAuthentication makes mTLS mandatory.

**Before STRICT: test with a pod outside the mesh.** It needs a temporary hole
in the NetworkPolicies, otherwise the policies block it and the test shows nothing:

```powershell
@'
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: mtls-test-to-postgres, namespace: itsm }
spec:
  podSelector: { matchLabels: { app: postgres } }
  policyTypes: [Ingress]
  ingress:
    - from: [ { podSelector: { matchLabels: { run: mtls-test } } } ]
      ports: [ { protocol: TCP, port: 5432 } ]
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: { name: mtls-test-egress, namespace: itsm }
spec:
  podSelector: { matchLabels: { run: mtls-test } }
  policyTypes: [Egress]
  egress:
    - to: [ { podSelector: { matchLabels: { app: postgres } } } ]
      ports: [ { protocol: TCP, port: 5432 } ]
    - to:
        - namespaceSelector: { matchLabels: { kubernetes.io/metadata.name: kube-system } }
          podSelector: { matchLabels: { k8s-app: kube-dns } }
      ports: [ { protocol: UDP, port: 53 }, { protocol: TCP, port: 53 } ]
'@ | kubectl apply -f -

kubectl run mtls-test -n itsm --rm -it --restart=Never --image=postgres:16-alpine `
  --labels="run=mtls-test,istio.io/dataplane-mode=none" -- pg_isready -h postgres -p 5432
```

The label `istio.io/dataplane-mode=none` takes this one pod out of the mesh, so
it connects in plaintext. Expected: `postgres:5432 - accepting connections`.
Postgres's ztunnel accepts the plaintext connection (PERMISSIVE).

**Now STRICT.** Create a new file `k8s/65-mesh.yaml` and add it to the
`resources` in `kustomization.yaml`:

```yaml
apiVersion: security.istio.io/v1
kind: PeerAuthentication
metadata:
  name: default          # "default" = applies to the whole namespace
  namespace: itsm
spec:
  mtls:
    mode: STRICT
```

```powershell
kubectl apply -k k8s
kubectl run mtls-test -n itsm --rm -it --restart=Never --image=postgres:16-alpine `
  --labels="run=mtls-test,istio.io/dataplane-mode=none" -- pg_isready -h postgres -p 5432
```

Expected: `postgres:5432 - no response`. The same pod, the same NetworkPolicies,
but ztunnel now drops the plaintext connection. In the ztunnel log there is an
error line for the connection, with a message about the connection not being
HBONE/mTLS.

Remove the temporary policies:

```powershell
kubectl delete networkpolicy mtls-test-to-postgres mtls-test-egress -n itsm
```

**Check again** as in M3: login, ticket page, websocket, probes. With STRICT this
also proves the gateway's traffic is HBONE. If it were plaintext, the app and
Keycloak would no longer be reachable from the browser. The kubelet probes are
exempt from STRICT (that's what the `169.254.7.127` rewrite is for), so the
pods stay `Ready`.

## M5. Cleanup: drop the plaintext ports

M1 kept the application ports (5432, 8080, `http`) next to 15008, so the
migration could go step by step. Since STRICT, nothing uses them between
meshed pods:

- the app, Keycloak and their init containers (`wait-postgres`,
  `wait-keycloak`) are in the mesh: ztunnel turns every connection into HBONE
  on 15008, the application port is only the target inside the tunnel;
- the ingress gateway speaks HBONE too (`ingress-network-policies.md`: its
  endpoints are `envoy://connect_originate/...`, its NetworkPolicy only allows
  15008 towards `itsm`);
- the kubelet probes have their own policy (`kubelet-probes`), which stays.

A plaintext port in an allow rule is therefore unused, and STRICT would reject
the connection anyway. Removing it makes the policies say what really happens
on the wire.

In `k8s/60-network-policies.yaml`, keep only 15008 in these rules:

| Policy | Rule | Remove |
|---|---|---|
| `postgres-from-app-and-keycloak` | ingress | `5432` |
| `itsm-demo-from-gateway` | ingress | `http` |
| `keycloak-from-gateway-and-app` | ingress | `http` |
| `itsm-demo-egress` | to postgres | `5432` |
| `itsm-demo-egress` | to keycloak | `8080` |
| `keycloak-egress` | to postgres | `5432` |

Not affected: the rule to the ingress gateway (443, the gateway is not in the
mesh), the rule to the egress waypoint (already 15008 only), `dns-egress` and
`kubelet-probes`. The comments on the 15008 lines can then go, or say
"HBONE only".

```powershell
kubectl apply -k k8s
kubectl rollout restart deploy/postgres deploy/keycloak deploy/itsm-demo -n itsm
kubectl get pods -n itsm -w
```

The restart tests the init containers too: `wait-postgres` and `wait-keycloak`
must pass. Then check as in M3: login, ticket page, websocket, and a holiday
lookup (the way to the egress waypoint).

## Rebuild

Nothing new to install: the `ambient` profile from `gateway-api.md` G0 already
brought istio-cni and ztunnel. The namespace label, NetworkPolicies and
PeerAuthentication come with `deploy.ps1`.

One ordering issue: on a fresh cluster `kubectl apply -k k8s` creates the
PeerAuthentication. Istio's CRDs must exist first, so Istio comes before the
first deploy (as it already must for the Gateway).

Note: see also the settings at G0 in gateway-api.md

## Compose

Nothing changes: no mesh in Compose. The containers talk plaintext over the
Compose network, as before.

## Next

- **AuthorizationPolicies**: one service account per Deployment
  (`serviceAccountName`, `automountServiceAccountToken: false` stays), then rules
  by identity: Postgres only from `sa/itsm-demo` and `sa/keycloak`, the app only
  from the gateway, and so on. Unlike the NetworkPolicies, these rules check the
  certificate, not the IP address.
- **Egress gateway** together with the NetworkPolicies.
