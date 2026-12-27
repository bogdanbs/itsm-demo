# Pod Security Admission

Before: every pod in `itsm` runs non-root, without privilege escalation,
without capabilities, with a seccomp profile and (mostly) a read-only root
filesystem (`security-context.md`). But nothing enforces it. A new Deployment,
a test pod or a later change that forgets the `securityContext` is accepted
without a word.

After: the namespaces themselves enforce a **Pod Security Standard**. The API
server rejects a pod that doesn't meet it, before it exists.

Kubernetes has three standards:

| Level | In short |
|---|---|
| `privileged` | no restrictions (the default for a namespace without labels) |
| `baseline` | no host namespaces, no `privileged`, no hostPath, no extra capabilities |
| `restricted` | baseline, plus: `runAsNonRoot`, `allowPrivilegeEscalation: false`, drop `ALL` capabilities, a seccomp profile, only "safe" volume types |

Pod Security Admission (built into the API server) reads them from namespace
labels, in three modes:

- `enforce`: violating pods are rejected;
- `warn`: the client (`kubectl`) shows a warning, the pod is accepted;
- `audit`: an entry in the API server's audit log (minikube doesn't write one by
  default, so not used here).

The plan per namespace:

| Namespace | Level | Why |
|---|---|---|
| `itsm` | `restricted` | already compliant |
| `istio-ingress`, `istio-egress` | `restricted` | the gateway pods only lack a seccomp profile; Istio lets you add it (P2) |
| `istio-system`, `kube-system` | unlabeled (`privileged`) | ztunnel, istio-cni, Calico and the control plane need host access by design |

## P0. Current state

A server-side dry run of the label shows which **running** pods would violate a
level, without changing anything:

```powershell
foreach ($ns in 'itsm','istio-ingress','istio-egress','istio-system','kube-system') {
  "== $ns"
  kubectl label --dry-run=server --overwrite ns $ns pod-security.kubernetes.io/enforce=restricted 2>&1
}
```

Expected:

- `itsm`: no warning;
- `istio-ingress`, `istio-egress`: the gateway pod violates `seccompProfile`;
- `istio-system`: ztunnel and istio-cni violate almost everything (root,
  capabilities, hostPath), istiod only `seccompProfile`;
- `kube-system`: Calico, etcd, the API server etc., host namespaces and
  privileged.

Replace `restricted` with `baseline` to see what remains at the lower level:
in `istio-system` and `kube-system` still the host access, everything else
passes.

## P1. `itsm`: enforce `restricted`

In `k8s/00-namespace.yaml`:

```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: itsm
  labels:
    istio.io/dataplane-mode: ambient
    pod-security.kubernetes.io/enforce: restricted
    pod-security.kubernetes.io/enforce-version: v1.37
    pod-security.kubernetes.io/warn: restricted
    pod-security.kubernetes.io/warn-version: latest
```

- **`enforce-version` pinned** to the cluster's version: a Kubernetes upgrade
  that tightens `restricted` doesn't suddenly reject pods.
- **`warn` on `latest`**: such a tightening shows up as a warning first, while
  `enforce` still uses the pinned version. Time to fix the pod before raising
  the pin.
- Labels only affect pods **created** afterwards. Running pods are not
  touched; that's why P0 checks them first.

```powershell
kubectl apply -k k8s
kubectl get ns itsm --show-labels
```

**Try it: a pod without `securityContext`.**

```powershell
kubectl run psa-bad -n itsm --image=busybox --restart=Never -- sleep 60
```

Expected: rejected, with the list of what's missing:

```
Error from server (Forbidden): pods "psa-bad" is forbidden: violates PodSecurity "restricted:v1.37":
allowPrivilegeEscalation != false (...), unrestricted capabilities (...),
runAsNonRoot != true (...), seccompProfile (...)
```

**The same as a Deployment** — this is the trap:

```powershell
kubectl create deployment psa-bad -n itsm --image=busybox -- sleep 3600
kubectl get deploy,rs -n itsm -l app=psa-bad
kubectl describe rs -n itsm -l app=psa-bad | Select-String "FailedCreate|forbidden" | Select-Object -First 2
```

Expected: the Deployment is **accepted** (with a warning from `warn`), `READY
0/1`. Admission checks pods, not Deployments: the ReplicaSet tries to create
the pod and gets `FailedCreate ... violates PodSecurity`. `kubectl apply` of a
broken Deployment succeeds; only the events say why nothing runs. The `warn`
label is what makes it visible at apply time.

```powershell
kubectl delete deployment psa-bad -n itsm
```

**A compliant test pod.** The tests in the earlier walkthroughs use
`kubectl run` without a `securityContext` (`authorization-policies.md` A2,
`egress-gateway.md` E4, `ambient-mesh.md` M4). In `itsm` they need one now. A
strategic-merge override adds it to the pod `kubectl run` generates; the
container name must be the pod name:

```powershell
$psa = '{"spec":{"securityContext":{"runAsNonRoot":true,"runAsUser":100,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"psa-test","securityContext":{"allowPrivilegeEscalation":false,"capabilities":{"drop":["ALL"]}}}]}}'
kubectl run psa-test -n itsm --rm -i --restart=Never --image=curlimages/curl `
  --override-type=strategic --overrides=$psa -- curl -s -o /dev/null -w "%{http_code}\n" http://itsm-demo:8080/
```

Expected: the pod starts (the answer itself is whatever the mesh policies
allow: `allow-nothing` denies an unknown identity, so `000` is fine here).

- `runAsUser: 100`: `curlimages/curl` runs as user 100 anyway; `runAsNonRoot`
  needs a numeric user to verify it, either from the image or from here.
- For another test pod, replace `psa-test` in both places. For
  `postgres:16-alpine` use `runAsUser: 70`.
- `postgres-backup.md` B6 (the wipe pod) has a compliant `securityContext`
  in its override.

**Restart everything once**, so every pod has gone through admission:

```powershell
kubectl rollout restart deploy -n itsm
kubectl get pods -n itsm -w
kubectl create job psa-backup-check -n itsm --from=cronjob/postgres-backup
kubectl wait --for=condition=complete job/psa-backup-check -n itsm --timeout=300s
kubectl delete job psa-backup-check -n itsm
```

All pods `Running`, the backup Job `Complete`.

## P2. The gateways: add the seccomp profile, then enforce

Istio generates the gateway Deployments from the Gateway resources. Editing the
Deployment directly doesn't last: Istio puts it back. The Gateway API way is
`spec.infrastructure.parametersRef`: a ConfigMap in the Gateway's namespace
whose `deployment` key is a strategic merge patch on top of what Istio
generates.

**Ingress**, in `k8s/40-gateway.yaml`, a new ConfigMap:

```yaml
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: itsm-gateway-options
  namespace: istio-ingress
data:
  deployment: |
    spec:
      template:
        spec:
          securityContext:
            seccompProfile:
              type: RuntimeDefault
```

and in the Gateway `itsm-gateway`, under `spec`:

```yaml
  infrastructure:
    parametersRef:
      group: ""
      kind: ConfigMap
      name: itsm-gateway-options
```

**Egress**, the same in `k8s/70-egress.yaml`. A new ConfigMap (the ConfigMap
must be in the Gateway's namespace):

```yaml
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: waypoint-options
  namespace: istio-egress
data:
  deployment: |
    spec:
      template:
        spec:
          securityContext:
            seccompProfile:
              type: RuntimeDefault
```

and in the existing Gateway `waypoint`, under `spec`, next to
`gatewayClassName` and `listeners`:

```yaml
  infrastructure:
    parametersRef:
      group: ""
      kind: ConfigMap
      name: waypoint-options
```

- **Strategic merge patch**: the pod's `securityContext` is merged, the
  existing `sysctls` entry (`net.ipv4.ip_unprivileged_port_start=0`, so the
  ingress gateway may listen on 80/443 without root) stays.
- The containers are already compliant (non-root 1337, no capabilities, no
  privilege escalation, read-only root). Only the pod-level seccomp profile is
  missing.

**First without the labels**, so a mistake doesn't stop a gateway:

```powershell
kubectl apply -k k8s
kubectl rollout status deploy/itsm-gateway-istio -n istio-ingress
kubectl rollout status deploy/waypoint -n istio-egress
kubectl get deploy itsm-gateway-istio -n istio-ingress -o jsonpath='{.spec.template.spec.securityContext}'
kubectl get deploy waypoint -n istio-egress -o jsonpath='{.spec.template.spec.securityContext}'
```

Expected: both show `"seccompProfile":{"type":"RuntimeDefault"}`, the ingress
one also the `sysctls`. Repeat P0 for the two namespaces: no warnings.

- If one of them doesn't change: Istio's documentation describes
  `parametersRef` for Gateways; for waypoints (`istio-waypoint`) it doesn't say
  either way. Then that namespace gets `enforce: baseline` and `warn:
  restricted` instead, and the warning stays as a reminder.

**Then the labels**, the same four as in P1: on the `istio-ingress` Namespace
in `40-gateway.yaml` and on `istio-egress` in `70-egress.yaml`.

```powershell
kubectl apply -k k8s
scripts/mesh-refresh.ps1
```

`mesh-refresh.ps1` restarts both gateways (and ztunnel): their new pods go
through admission. Then the app: login, a holiday lookup (egress waypoint).

**`kubectl debug`** in `istio-ingress` (`ingress-network-policies.md` I0) needs
a compliant debug container now: `--profile=restricted` sets the
`securityContext`, and `--custom` with `{"securityContext":{"runAsUser":100}}`
adds the numeric user. Without it the kubelet refuses to start the container:
`curlimages/curl` names its user (`curl_user`), and `runAsNonRoot` can only be
verified with a number. The I0 command has both.

## P3. What stays `privileged`

`istio-system` and `kube-system` get no labels. Without labels the cluster
default applies, which is `privileged` (until P4 makes it `baseline` and
exempts these two namespaces explicitly). ztunnel and istio-cni configure the
node's network (host namespaces, capabilities, hostPath); Calico and the
control plane too. That's what they're for; the protection here is who may
create pods in these namespaces (RBAC), not Pod Security.

## P4. A cluster-wide default instead of `privileged`

P1 to P3 protect the namespaces that carry labels. Every other namespace,
including every **new** one, still starts as `privileged`: a namespace created
by a Helm chart, a test, a typo (`-n itms`) accepts a privileged pod with
hostPath without a word.

The API server can take a default for namespaces **without** labels, from an
`AdmissionConfiguration` file (`--admission-control-config-file`):

- `enforce: baseline` by default: no privileged pods, no host namespaces, no
  hostPath; ordinary images without a `securityContext` still run;
- `warn: restricted`: a warning for everything that isn't hardened;
- `kube-system` and `istio-system` **exempt**: they need host access by design
  (P3);
- namespaces with labels (`itsm`, `istio-ingress`, `istio-egress`) keep their
  own levels: labels win over the default.

Same mechanism as the etcd encryption (`etcd-encryption.md` F2/F3): a file in
the node under `/var/lib/minikube/certs` (the API server mounts that
directory), put there by minikube's file sync, and a start flag.

### P4a. Current state: a new namespace accepts anything

A server-side dry run goes through admission like a real create, but nothing
is stored:

```powershell
kubectl create namespace psa-default-test
$priv = '{"spec":{"containers":[{"name":"priv","image":"busybox","command":["sleep","60"],"securityContext":{"privileged":true}}]}}'
kubectl run priv -n psa-default-test --image=busybox --dry-run=server -o name --overrides=$priv
```

Expected: `pod/priv` (accepted). A privileged container: root on the node.

### P4b. The configuration file

In the repo, `minikube/admission-config.yaml` (no secrets in it, so plain in
git):

```yaml
apiVersion: apiserver.config.k8s.io/v1
kind: AdmissionConfiguration
plugins:
  - name: PodSecurity
    configuration:
      apiVersion: pod-security.admission.config.k8s.io/v1
      kind: PodSecurityConfiguration
      defaults:                       # for namespaces without pod-security labels
        enforce: baseline
        enforce-version: v1.37
        warn: restricted
        warn-version: latest
      exemptions:
        namespaces: [kube-system, istio-system]
```

- **Exemptions** switch Pod Security off for these namespaces completely, labels
  or not. Unlike a label, an exemption isn't visible in the cluster (`kubectl
  get ns --show-labels` shows nothing): this file is the documentation.
- `cert-manager`, `default`, `kube-public`, `kube-node-lease` get `baseline`.
  cert-manager even meets `restricted` (P0), the others are empty.
- No `audit`: minikube writes no API server audit log by default.

Copy it into minikube's file sync folder (minikube copies everything under
`.minikube\files\` into the node at every start):

```powershell
$dir = "$env:USERPROFILE\.minikube\files\var\lib\minikube\certs\admission"
New-Item -ItemType Directory -Force $dir | Out-Null
Copy-Item minikube/admission-config.yaml "$dir\admission-config.yaml"
```

### P4c. Restart the API server with it

**Both `--extra-config` flags in the same command.** The etcd encryption flag
is already stored in the profile; pass it again so it can't get lost. Without
it the API server can no longer read any Secret.

```powershell
minikube stop
minikube start `
  --extra-config=apiserver.encryption-provider-config=/var/lib/minikube/certs/encryption/encryption-config.yaml `
  --extra-config=apiserver.admission-control-config-file=/var/lib/minikube/certs/admission/admission-config.yaml
```

Check both flags and the profile:

```powershell
(kubectl -n kube-system get pod -l component=kube-apiserver -o json | ConvertFrom-Json).items[0].spec.containers[0].command | Select-String "encryption|admission-control-config"
(Get-Content "$env:USERPROFILE\.minikube\profiles\minikube\config.json" | ConvertFrom-Json).KubernetesConfig.ExtraOptions
```

Expected: `--encryption-provider-config=...` and
`--admission-control-config-file=...` in the API server command; both entries
in `ExtraOptions`.

- **Secrets still readable**: `kubectl get secret itsm-db -n itsm -o
  jsonpath='{.data.DB_NAME}'` returns a value, the app's pods start.
- **If the API server doesn't come up** (`kubectl`: connection refused): a typo
  in the file. Fix it under `.minikube\files\...`, `minikube start` again;
  `minikube logs | Select-String admission`.
- Then as after every restart: `minikube tunnel` again, `scripts/mesh-refresh.ps1`.

### P4d. Check

**The new namespace** (P4a again):

```powershell
kubectl run priv -n psa-default-test --image=busybox --dry-run=server -o name --overrides=$priv
kubectl run plain -n psa-default-test --image=busybox --dry-run=server -o name -- sleep 60
```

Expected:

1. `forbidden: violates PodSecurity "baseline:v1.37": privileged (container
   "priv" must not set securityContext.privileged=true)`;
2. `pod/plain`, accepted, after a `Warning: would violate PodSecurity
   "restricted:latest": ...`: an ordinary image passes `baseline`, the warning
   says what's missing for `restricted`.

**The exemptions**: the same privileged pod in `kube-system` is accepted
(`kubectl run priv -n kube-system ... --dry-run=server`), and the real thing:

```powershell
kubectl rollout restart ds/istio-cni-node -n istio-system
kubectl rollout status ds/istio-cni-node -n istio-system
scripts/mesh-refresh.ps1
```

istio-cni and ztunnel come back: they're privileged and use hostPath, and
`istio-system` is exempt.

**The labeled namespaces** are unchanged: the P1 test (`psa-bad` in `itsm`) is
still rejected with `restricted:v1.37`, not `baseline`.

```powershell
kubectl delete namespace psa-default-test
```

## Rebuild

Nothing new to install: Pod Security Admission is part of the API server. The
labels and the gateway options come with `deploy.ps1`.

**New minikube cluster**: copy `minikube/admission-config.yaml` into
`.minikube\files\...` (P4b) **before** the first `minikube start`, and start with
both `--extra-config` flags (P4c), together with the other start options. The
etcd encryption config must be there too (`etcd-encryption.md`).

When minikube gets a newer Kubernetes version: watch for `warn` messages, then
raise `enforce-version`, in the namespace labels and in
`minikube/admission-config.yaml` (then restart as in P4c).

## Compose

Not applicable. The equivalent is in `docker-compose.yml` itself
(`security_opt: no-new-privileges`, `cap_drop`, `read_only`), as in
`security-context.md`.

## Next

- **`cert-manager`** passes `restricted` too (P0 with that namespace). It's
  installed from upstream manifests, so the label would be a `kubectl label`
  after each install, or a patch in the install step.
