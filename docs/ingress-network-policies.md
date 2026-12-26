# NetworkPolicies for `istio-ingress`

Before: `itsm` and `istio-egress` deny everything by default and allow only
what they need. `istio-ingress`, the namespace of the ingress gateway, has no
NetworkPolicies at all. The gateway pod may connect anywhere (the internet, the
Kubernetes API, any pod), and any pod in the cluster may connect to every port
of the gateway, including its status and metrics ports.

The gateway is the only pod that takes traffic from outside the cluster. If it
is ever compromised, it shouldn't be the one pod with open doors.

After: the same pattern as in `istio-egress`. Deny by default, then exactly
what the gateway needs:

```
                     istio-ingress                        itsm
 browser  ──80/443──► ┌───────────────────────┐  HBONE   ┌──────────────┐
 itsm-demo ──443────► │ itsm-gateway-istio    │─────────►│ itsm-demo    │
                      │ (Envoy)               │  :15008  │ keycloak     │
                      └───────────────────────┘          └──────────────┘
                         │ 15012       │ 53
                         ▼             ▼
                       istiod       kube-dns
        ╳ everything else, in and out: blocked by Calico
```

- **In: 80 and 443**, from anywhere. Browsers (through `minikube tunnel`) and
  the app itself: it calls Keycloak by its external name
  `https://keycloak.itsm.test`, which the CoreDNS rewrite sends to the gateway
  (`gateway-api.md`).
- **Out to `itsm`: only 15008.** The gateway is not in the mesh itself
  (`istio.io/dataplane-mode=none`), but it speaks HBONE to meshed pods. It never
  uses 8080 directly. You can see this in its endpoints:

  ```powershell
  istioctl proxy-config endpoints deploy/itsm-gateway-istio -n istio-ingress | Select-String "itsm-demo|keycloak"
  ```

  ```
  envoy://connect_originate/10.244.x.x:8080   HEALTHY   OK   outbound|8080||itsm-demo.itsm.svc.cluster.local
  ```

  `connect_originate` means a CONNECT tunnel to the pod's port 15008, with 8080
  as the target inside the tunnel. Calico only sees 15008.
- **Out to istiod: 15012** (configuration, its certificate, and the TLS
  certificate `itsm-tls`: istiod reads the Secret and hands it to the gateway).
- **Out to DNS**: pilot-agent resolves `istiod.istio-system.svc` (`CA_ADDR` in
  the pod's env).

The resources go into `k8s/40-gateway.yaml`, which already holds the
`istio-ingress` namespace and the Gateway (as `70-egress.yaml` does for
`istio-egress`).

## I0. Current state

Two directions to test: what the gateway can reach, and who can reach the
gateway.

**Out of the gateway.** The gateway image is distroless (no shell, no curl). An
ephemeral debug container shares the pod's network namespace, so Calico treats
its traffic as the gateway's:

```powershell
$gwPod = kubectl get pod -n istio-ingress -l gateway.networking.k8s.io/gateway-name=itsm-gateway -o jsonpath='{.items[0].metadata.name}'
'{"securityContext":{"runAsUser":100}}' | Set-Content "$env:TEMP\debug-curl.json"
kubectl debug -n istio-ingress $gwPod -i --quiet --image=curlimages/curl `
  --profile=restricted --custom="$env:TEMP\debug-curl.json" -- sh -c `
  'for u in https://example.com https://kubernetes.default/version; do echo "$u $(curl -sk -m 5 -o /dev/null -w %{http_code} $u)"; done'
```

Expected now: an HTTP code for both, e.g. `200` for `example.com` and `200` or
`401`/`403` for the Kubernetes API. The gateway can reach the internet and the
API server.

- `--profile=restricted` and `--custom`: `istio-ingress` enforces the Pod
  Security Standard `restricted` (`pod-security.md`), ephemeral containers
  included. The profile sets the required `securityContext`; `--custom` adds the
  numeric user, because the image names its user (`curl_user`) and the kubelet
  can only verify `runAsNonRoot` with a number.
- `kubectl debug` adds an ephemeral container to the pod spec. It can't be
  removed. It stays listed until the pod is replaced, e.g. by the next
  `mesh-refresh.ps1` (or `kubectl rollout restart deploy/itsm-gateway-istio -n
  istio-ingress`). Each run adds another one; that's harmless.

**Into the gateway.** A test pod in `default` (no NetworkPolicies, not in the
mesh):

```powershell
$gwIp = kubectl get pod -n istio-ingress $gwPod -o jsonpath='{.status.podIP}'
kubectl run ingress-test -n default --rm -i --restart=Never --image=curlimages/curl -- sh -c `
  "sleep 2; echo 443 `$(curl -sk -m 5 -o /dev/null -w %{http_code} --resolve itsm.itsm.test:443:$gwIp https://itsm.itsm.test/); echo 80 `$(curl -s -m 5 -o /dev/null -w %{http_code} -H 'Host: itsm.itsm.test' http://$gwIp/); echo 15021 `$(curl -s -m 5 -o /dev/null -w %{http_code} http://${gwIp}:15021/healthz/ready)"
```

- `$gwIp` is filled in by PowerShell; `` `$( `` reaches the shell in the pod as
  `$(`, so the curls run there.
- `sleep 2`: `kubectl run -i` attaches a moment after the pod starts; without
  it the first lines of output can get lost.
- `--resolve`: the HTTPS listener only answers for `*.itsm.test` (SNI). A
  request to the bare IP gets no TLS handshake.

Expected now:

```
443 200
80 301
15021 200
```

`80` answers with the redirect to HTTPS.

## I1. NetworkPolicies

In `k8s/40-gateway.yaml`:

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: default-deny
  namespace: istio-ingress
spec:
  podSelector: {}
  policyTypes: [Ingress, Egress]
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: itsm-gateway
  namespace: istio-ingress
spec:
  podSelector:
    matchLabels: { gateway.networking.k8s.io/gateway-name: itsm-gateway }
  policyTypes: [Ingress, Egress]
  ingress:
    - ports:                                # from anywhere: browsers and the app
        - { protocol: TCP, port: 80 }
        - { protocol: TCP, port: 443 }
  egress:
    - to:                                   # meshed backends, HBONE only
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: itsm }
          podSelector:
            matchExpressions:
              - { key: app, operator: In, values: [itsm-demo, keycloak] }
      ports:
        - { protocol: TCP, port: 15008 }
    - to:                                   # istiod: configuration and certificates
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: istio-system }
          podSelector:
            matchLabels: { app: istiod }
      ports:
        - { protocol: TCP, port: 15012 }
    - to:                                   # DNS: pilot-agent resolves istiod
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: kube-system }
          podSelector:
            matchLabels: { k8s-app: kube-dns }
      ports:
        - { protocol: UDP, port: 53 }
        - { protocol: TCP, port: 53 }
```

- **An ingress rule with `ports` and no `from`** means: from any source, but
  only these ports. Port 15021 (status), 15020 and 15090 (metrics) are closed
  for other pods.
- **Kubelet probes** on 15021 come from the node, which Calico lets through (as
  for the waypoint in `egress-gateway.md`). The gateway pod is not in the
  ambient data plane, so no `169.254.7.127` rule.
- **`itsm` stays as it is.** Its ingress policies already allow the gateway (by
  namespace and pod label), and its AuthorizationPolicies check the gateway's
  identity `istio-ingress/sa/itsm-gateway-istio`.
- **Postgres is not in the egress rule**: the gateway has no route to it.

```powershell
kubectl apply -k k8s
kubectl get netpol -n istio-ingress
```

## I2. Check

**The app works:** log in (the browser goes through the gateway, the app's
token call to Keycloak too), open a ticket, check that the websocket updates
arrive.

**Out of the gateway:** repeat the `kubectl debug` command from I0.

Expected: `000` for both after 5 s. The gateway can't reach the internet or the
API server anymore.

**Into the gateway:** repeat the `ingress-test` command from I0.

Expected: `443` and `80` as before, `15021` now `000`.

**Restart test**, as for the waypoint: without the istiod rule the running pod
keeps working, and the mistake only shows on the next restart.

```powershell
kubectl rollout restart deploy/itsm-gateway-istio -n istio-ingress
kubectl rollout status deploy/itsm-gateway-istio -n istio-ingress
```

The pod must reach `1/1` and the app must still work. This also removes the
ephemeral debug containers.

## I3. Find out: where does the tunnel traffic come from?

`minikube tunnel` also exposes 15021 on `127.0.0.1` (the LoadBalancer Service
has the port). From Windows:

```powershell
curl.exe -s -m 5 -o NUL -w "%{http_code}`n" http://127.0.0.1:15021/healthz/ready
```

- **`000`**: the tunnel traffic is subject to the NetworkPolicy like any pod
  traffic; the `80`/`443` rule is what lets the browser in.
- **`200`**: the tunnel traffic reaches the pod from the node itself, and
  Calico lets node traffic into local pods (as with the kubelet probes). Then
  the NetworkPolicy doesn't filter browser traffic at all; it only filters
  traffic from other pods.

Either way the browser path works. The answer tells you what the `ingress` rule
actually protects in this setup.

**Result here: `200`.** With minikube's Docker driver, `minikube tunnel`
forwards from the node to the Service, so the traffic arrives from the node and
Calico lets it in. The `ingress` rule only filters traffic from other pods
(15021 closed, as the `ingress-test` pod showed in I2). The browser path is
protected by what the tunnel exposes, not by the NetworkPolicy. On a real
cluster with a cloud load balancer it depends on how the traffic reaches the
pod: with `externalTrafficPolicy: Local` it keeps the client's address and the
`80`/`443` rule applies; with `Cluster` it may be rewritten to a node address
on the way. That's a question for the cluster's CNI documentation.

## Rebuild

Nothing new to install. The NetworkPolicies come with `deploy.ps1`.

## Compose

Nothing changes: no gateway in Compose.

## Next

- **Optional cleanup in `itsm`**: `itsm-demo-from-gateway` and
  `keycloak-from-gateway-and-app` still allow the named port `http` next to
  15008. Since the mesh, every caller (the gateway and the app) comes over
  HBONE, so `http` is no longer used. The kubelet probes have their own policy.
- **L7 rules on the inbound side**: a waypoint for `itsm` (e.g. only `GET` on
  `/realms/...` for Keycloak from the app). Note: traffic from the ingress
  gateway skips the destination waypoint unless the Service has the label
  `istio.io/ingress-use-waypoint=true`.
- **Permanent Keycloak admin**, kept in the encrypted secrets.
