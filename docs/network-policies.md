# NetworkPolicies

Before: every pod in the cluster can open a connection to every other pod.
`postgres:5432` in namespace `itsm` can be reached from `default`, `orders`, or any
pod someone starts with `kubectl run`. Only the password protects the database.

After: pods in `itsm` accept only the connections they need. Postgres accepts only
the app and Keycloak. The app and Keycloak accept only the ingress controller (and
the app may call Keycloak directly).

## Who talks to whom

| From | To | Port | Why |
|---|---|---|---|
| ingress-nginx (namespace `ingress-nginx`) | itsm-demo | 8080 (`http`) | browser → `itsm.itsm.test` |
| ingress-nginx | keycloak | 8080 (`http`) | browser → `keycloak.itsm.test`, and the app's OIDC calls (see below) |
| itsm-demo (init container `wait-keycloak`) | keycloak | 8080 | `http://keycloak:8080/...` via the Service |
| itsm-demo (app + init container `wait-postgres`) | postgres | 5432 | JDBC, `pg_isready` |
| keycloak | postgres | 5432 | Keycloak's own database |
| kubelet (node) | all pods | probe ports | liveness/readiness probes |

The app reaches Keycloak at `http://keycloak.itsm.test`. The `hostAliases` entry
points that name to the node IP `192.168.49.2`, where the ingress controller listens
on hostPort 80. Keycloak therefore sees those calls coming **from the ingress
controller**, not from the app pod.

Init containers belong to the pod and have its labels (`app: itsm-demo`), so the
rules for the app cover them too.

## N0. Does the cluster enforce NetworkPolicies?

The API server accepts NetworkPolicy objects in every cluster. The **CNI plugin**
enforces them. A cluster whose CNI doesn't support them stores the policies and
ignores them, with no warning. This minikube uses `kindnet`
(`kubectl get ds -n kube-system`). Recent kindnet versions enforce policies, older
ones don't, so test it in a throwaway namespace:

```powershell
kubectl create namespace np-check
kubectl run web -n np-check --image=nginx:alpine --labels=app=web --port=80
kubectl expose pod web -n np-check --port=80
kubectl wait pod/web -n np-check --for=condition=Ready

# 1. without a policy: prints the nginx welcome page
kubectl run client -n np-check --rm -it --image=busybox:1.36 --restart=Never -- wget -q -T 3 -O- http://web

# 2. deny all incoming traffic in the namespace
@'
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: deny-all
  namespace: np-check
spec:
  podSelector: {}
  policyTypes: [Ingress]
'@ | kubectl apply -f -

# 3. same call again: must fail with "download timed out"
kubectl run client -n np-check --rm -it --image=busybox:1.36 --restart=Never -- wget -q -T 3 -O- http://web

kubectl delete namespace np-check
```

If step 3 still prints the page, policies aren't enforced. The default kindnet of
this minikube (v1.38.1) doesn't enforce them, so the cluster has to be recreated
with Calico, see N0b.

## N0b. Recreate the cluster with Calico

The CNI is chosen when the cluster is created; it can't be switched on an existing
one. `minikube delete` removes the node container and with it **everything in the
cluster**: all namespaces, PVC data (the hostpath provisioner stores it inside the
node, under `/tmp/hostpath-provisioner`; the `Retain` policy doesn't help), Secrets,
addons, built images. Compose data on the PC isn't affected.

What survives: `%USERPROFILE%\.minikube\files\` (a plain `minikube delete` only
removes the profile and the node; `--purge` would remove all of `.minikube`), so the
etcd encryption config from `etcd-encryption.md` F2 is still there. Check first:

```powershell
Test-Path "$env:USERPROFILE\.minikube\files\var\lib\minikube\certs\encryption\encryption-config.yaml"
```

If `False`: restore it from git (`sops decrypt --output <that path> secrets/minikube/encryption-config.yaml`).

**Prerequisite: a current WSL kernel.** Docker Desktop, and with it the minikube
node, runs on the WSL2 kernel. Calico 3.32 (bundled with minikube 1.39) needs two
kernel features that the old WSL kernel 5.15 (WSL 2.1.5) was built without:

| Kernel option | Symptom without it |
|---|---|
| `CONFIG_SECURITYFS` | calico-node `CreateContainerError`: `failed to mkdir "/sys/kernel/security": read-only file system` (the manifest mounts it; containerd 2.x tries to create the missing host path) |
| `CONFIG_NF_TABLES_ARP` | calico-node `Running` but `0/1`, Felix log: `Chain of type "filter" is not supported` for `table arp calico-arp` |

Meanwhile every pod on the node stays in `ContainerCreating` (`plugin type="calico"
failed ... check that the calico/node container is running`); minikube reports it
as "Verifying ingress addon..." hanging. Check and update:

```powershell
minikube ssh -- 'zcat /proc/config.gz | grep -E "NF_TABLES_ARP|SECURITYFS"'   # both =y needed
wsl --update            # admin PowerShell; stop minikube tunnel first
wsl --shutdown          # stops Docker Desktop and all distros
wsl --version           # kernel 6.x (here: WSL 3.0.5, kernel 6.18.58)
```

Then start Docker Desktop again.

1. Stop `minikube tunnel` (Ctrl+C in its admin terminal), then delete (still with
   the old minikube version):

   ```powershell
   minikube delete
   ```

2. Upgrade minikube (the cluster is gone anyway, so there's no upgrade path to
   worry about). minikube v1.38.1 supports Kubernetes up to v1.35.1; v1.39.0
   supports v1.36 and v1.37 (default v1.37.0). minikube here is a plain exe at
   `C:\Tools\minikube\minikube.exe` (no winget/Chocolatey package), so replace it.
   No minikube process may be running (tunnel stopped):

   ```powershell
   $exe = 'C:\Tools\minikube\minikube.exe'
   Copy-Item $exe "$exe.v1.38.1"                    # keep the old one for going back
   Invoke-WebRequest https://github.com/kubernetes/minikube/releases/download/v1.39.0/minikube-windows-amd64.exe -OutFile $exe
   minikube version                                  # v1.39.0
   minikube config defaults kubernetes-version       # v1.37.0 at the top
   ```

   Kubernetes and kubectl versions: kubectl supports servers one minor version
   older or newer. Docker Desktop's kubectl is v1.36.1 (`kubectl version --client`),
   so a v1.37 server is fine; a later upgrade to 1.38 would need a newer kubectl.

3. Create the cluster: same driver and size as before, Kubernetes v1.37.0, plus
   Calico and the etcd encryption from the start (no restart needed as in F3; the old profile with its `--extra-config` is gone, so the option has to be given again):

   ```powershell
   minikube start --driver=docker --cpus=2 --memory=16300 --kubernetes-version=v1.37.0 `
     --cni=calico `
     --extra-config=apiserver.encryption-provider-config=/var/lib/minikube/certs/encryption/encryption-config.yaml
   ```

4. Calico runs, and the node IP is still the one in `hostAliases` (`k8s/20-app.yaml`):

   ```powershell
   kubectl get pods -n kube-system -l k8s-app=calico-node   # 1/1 Running
   minikube ip                                               # 192.168.49.2
   ```

5. Addons, and the ingress controller as LoadBalancer for the tunnel (in
   PowerShell 7 the JSON needs no `\"` escaping, unlike the README's 5.1 variant):

   ```powershell
   minikube addons enable ingress
   minikube addons enable metrics-server
   kubectl patch svc -n ingress-nginx ingress-nginx-controller --type merge -p '{"spec":{"type":"LoadBalancer"}}'
   ```

   Then `minikube tunnel` again in the admin terminal.

6. Namespace and Secrets first, so the pods don't start without them:

   ```powershell
   kubectl apply -f k8s/00-namespace.yaml
   Get-ChildItem secrets/k8s/*.sops.yaml | ForEach-Object { sops decrypt $_.FullName | kubectl apply -f - }
   ```

7. Deploy (builds the image again, applies `k8s/`):

   ```powershell
   .\scripts\deploy.ps1
   ```

   Postgres starts empty and runs `k8s/postgres/init-keycloak-db.sh` (see below)
   once. Flyway creates the app schema, Keycloak creates its tables and imports
   the realm from the ConfigMap (users from `keycloak-users`).

8. Checks:
   - etcd encryption: `etcd-encryption.md` F1 shows the `k8s:enc:secretbox:v1:key1:`
     prefix (all Secrets were written after the start, so F4 isn't needed).
   - App: log in at `http://itsm.itsm.test/itsm-demo/`, create a ticket.
   - Repeat N0: step 3 must now time out.
   - Context `itsm-dev` (`security-setup.md`): the old token was signed by the
     deleted cluster. Create a new one (`kubectl create token ...` and
     `kubectl config set-credentials ...` from there).

### What the rebuild revealed: Keycloak's database

The first rebuild failed: Keycloak restarted in a loop with `password
authentication failed for user "keycloak"`, Postgres logged `Role "keycloak" does
not exist`, and the app hung at `Init:1/2` (`wait-keycloak`). The postgres image
only creates `POSTGRES_USER`/`POSTGRES_DB` (the app's). Keycloak's role and
database had been created by hand once in the old cluster and were in no manifest.
A rebuild from scratch is the test for that kind of gap.

Fix, now in the manifests: the postgres image runs the scripts in
`/docker-entrypoint-initdb.d` once, when the data directory is empty.

- `k8s/postgres/init-keycloak-db.sh` creates role and database with the
  credentials from the `keycloak-runtime` Secret (psql variables `:"kc_user"` and
  `:'kc_pass'` do the quoting; the quoted heredoc `<<'EOSQL'` stops the shell from
  expanding anything).
- `k8s/kustomization.yaml`: `configMapGenerator` entry `postgres-init` for it.
- `k8s/10-postgres.yaml`: `KC_DB_USERNAME`/`KC_DB_PASSWORD` from
  `keycloak-runtime`, the ConfigMap mounted at `/docker-entrypoint-initdb.d`.
- `.gitattributes`: `*.sh text eol=lf`. With `core.autocrlf=true`, Git would check
  the script out with CRLF, Kustomize would put that into the ConfigMap, and
  `EOSQL\r` no longer ends the heredoc. That would only show at the next rebuild.

The script only runs on an empty data directory. To run it on an existing
cluster, start with a new volume (deletes all data):

```powershell
kubectl scale deploy/postgres -n itsm --replicas=0
kubectl delete pvc postgres-data -n itsm
kubectl apply -k k8s
kubectl logs -n itsm deploy/postgres | Select-String 'init-keycloak|CREATE'
```

**Duplicate list entries: `kubectl apply` can drop them.** A first version of the
change listed the `data` volume mount twice. The server dry run accepted it, but
the applied pod template had **no** `data` mount at all (the three-way merge
removed the entry), so Postgres wrote into the container's own filesystem for over
an hour, and everything was gone when the corrected manifest mounted the volume
again (empty PVC → init again → empty databases). Check what a ReplicaSet really
got, not only the manifest:

```powershell
kubectl get rs -n itsm -l app=postgres -o jsonpath='{range .items[*]}{.metadata.name} {.spec.template.spec.containers[0].volumeMounts}{"\n"}{end}'
```

**Then restart Keycloak and the app, in this order.** Both create their schema
only at startup (Keycloak its tables, the app via Flyway). Pods that were running
when the volume was replaced keep running against the new, empty database: the
app logged `Connection to postgres:5432 refused` while Postgres was initialising
(during init it only listens on the Unix socket), then found 0 tables, while
`/health/ready` still said `UP`. Keycloak first, because the app's init container
waits for it:

```powershell
kubectl rollout restart deploy/keycloak -n itsm
kubectl rollout status deploy/keycloak -n itsm
kubectl rollout restart deploy/itsm-demo -n itsm
kubectl rollout status deploy/itsm-demo -n itsm
kubectl exec -n itsm deploy/postgres -- sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dt"'
```

## N1. Default deny for the namespace

`k8s/60-network-policies.yaml`:

```yaml
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: default-deny-ingress
  namespace: itsm
spec:
  podSelector: {}          # all pods in the namespace
  policyTypes: [Ingress]   # no ingress rules → nothing gets in
```

How policies combine: a pod that **no** policy selects accepts everything. Once
**any** policy selects a pod (here: all of them), the pod accepts only what at
least one policy allows. Policies only add allowed traffic. There are no "deny"
rules, so their order doesn't matter.

This only restricts incoming traffic. Outgoing traffic (egress) stays open, see N5.

## N2. Postgres: only the app and Keycloak

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: postgres-from-app-and-keycloak
  namespace: itsm
spec:
  podSelector:
    matchLabels: { app: postgres }
  policyTypes: [Ingress]
  ingress:
    - from:
        - podSelector: { matchLabels: { app: itsm-demo } }
        - podSelector: { matchLabels: { app: keycloak } }
      ports:
        - { protocol: TCP, port: 5432 }
```

A `podSelector` inside `from` without a `namespaceSelector` means "pods in the
policy's own namespace". A pod labelled `app: itsm-demo` in another namespace
doesn't get in.

## N3. App and Keycloak: from the ingress controller

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: itsm-demo-from-ingress
  namespace: itsm
spec:
  podSelector:
    matchLabels: { app: itsm-demo }
  policyTypes: [Ingress]
  ingress:
    - from:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: ingress-nginx }
          podSelector:
            matchLabels: { app.kubernetes.io/name: ingress-nginx }
      ports:
        - { protocol: TCP, port: http }
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: keycloak-from-ingress-and-app
  namespace: itsm
spec:
  podSelector:
    matchLabels: { app: keycloak }
  policyTypes: [Ingress]
  ingress:
    - from:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: ingress-nginx }
          podSelector:
            matchLabels: { app.kubernetes.io/name: ingress-nginx }
        - podSelector: { matchLabels: { app: itsm-demo } }
      ports:
        - { protocol: TCP, port: http }
```

- `kubernetes.io/metadata.name` is a label Kubernetes puts on every namespace
  automatically, so it can't drift from the namespace name.
- **AND vs. OR**: `namespaceSelector` and `podSelector` in the **same** list item
  (no `-` before `podSelector`) mean "pods with this label in that namespace". As
  two separate items (`- namespaceSelector`, `- podSelector`), they would mean
  "any pod in that namespace, **or** pods with this label in `itsm`". A single
  `-` makes the difference.
- `port: http` refers to the named container port of the **target** pod, so the
  policy doesn't repeat the number.
- Not allowed: the debug port 8787 and Keycloak's management port 9000 from other
  pods. `kubectl port-forward` still works: it goes through the kubelet into the
  pod and isn't subject to NetworkPolicies.
- Probes come from the kubelet on the node. Most CNIs always allow node → pod
  traffic, but that isn't guaranteed. Watch the READY column after applying.

## N4. Kustomize

`k8s/kustomization.yaml`:

```yaml
resources:
  ...
  - 50-rbac.yaml
  - 60-network-policies.yaml
```

Apply with `kubectl apply -k k8s`. The policies take effect immediately, without a
pod restart.

## Check

```powershell
kubectl get networkpolicy -n itsm
kubectl describe networkpolicy postgres-from-app-and-keycloak -n itsm
```

1. **Everything still works**: log in at `http://itsm.itsm.test/itsm-demo/`, open
   a ticket, and check `curl.exe http://itsm.itsm.test/itsm-demo/api/health/ready`.
2. **The init containers get through**: `kubectl rollout restart deploy/itsm-demo -n itsm`,
   then `kubectl get pods -n itsm -w`. The pod must go through `Init:0/2` →
   `Init:1/2` → `Running` → `1/1`.
3. **Postgres refuses others**: a pod without the right label in `itsm`, and one in
   another namespace. Both should print `no response`:

   ```powershell
   kubectl run np-test -n itsm --rm -it --image=postgres:16-alpine --restart=Never -- pg_isready -h postgres -t 3
   kubectl run np-test -n default --rm -it --image=postgres:16-alpine --restart=Never -- pg_isready -h postgres.itsm -t 3
   ```

   Same command with the label of the app: `accepting connections` (the policy
   trusts labels, so anyone who can create pods in `itsm` can get in this way):

   ```powershell
   kubectl run np-test -n itsm --labels=app=itsm-demo --rm -it --image=postgres:16-alpine --restart=Never -- pg_isready -h postgres -t 3
   ```

4. **Keycloak and the app refuse others** (`download timed out`):

   ```powershell
   kubectl run np-test -n default --rm -it --image=busybox:1.36 --restart=Never -- wget -q -T 3 -O- http://keycloak.itsm:8080/realms/itsm
   ```

## N5. Egress: outgoing traffic

N1–N4 control who may connect **to** a pod. Egress controls where a pod may
connect **to**. It limits the damage of a compromised pod: an attacker in the app
container can't reach the internet, other namespaces, or the database of another
service. Postgres needs no outgoing connection at all.

### Who connects where

| From | To | Port | Why |
|---|---|---|---|
| itsm-demo, keycloak | CoreDNS (`kube-system`, `k8s-app: kube-dns`) | 53 UDP + TCP | resolving `postgres`, `keycloak`, … |
| itsm-demo (app + `wait-postgres`) | postgres | 5432 | JDBC, `pg_isready` |
| itsm-demo (`wait-keycloak`) | keycloak | 8080 | `http://keycloak:8080/...` |
| itsm-demo (app) | ingress controller (`ingress-nginx`) | 80 | OIDC calls to `http://keycloak.itsm.test` |
| keycloak | postgres | 5432 | Keycloak's database |
| postgres | – | – | nothing |

Not needed: replies. Policies are stateful: the answer to an allowed incoming
connection (browser → app, kubelet probe → pod) goes out without an egress rule.
Keycloak runs `start-dev` (local caches, no cluster traffic between Keycloak pods).

**Which destination does the policy see?** The app calls `keycloak.itsm.test`,
which `hostAliases` points at the node IP `192.168.49.2`, port 80. The ingress
controller listens there via `hostPort: 80`. A hostPort is an iptables DNAT rule in
the node (`CNI-HOSTPORT-DNAT`, from the `portmap` CNI plugin): it rewrites the
destination to the ingress controller **pod** (`10.244.x.x:80`) before Calico
checks the policy. Service IPs work the same way (kube-proxy DNATs `10.96.x.x`
to a pod IP first). So the rule names the ingress controller pods, not
`ipBlock: 192.168.49.2/32`. The experiment below shows it.

### N5.1 Default deny for outgoing traffic

Add to `k8s/60-network-policies.yaml`:

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: default-deny-egress
  namespace: itsm
spec:
  podSelector: {}
  policyTypes: [Egress]    # no egress rules → nothing gets out, not even DNS
```

(It could also be one policy with `policyTypes: [Ingress, Egress]`; two separate
ones make each easy to find and to remove on its own.)

### N5.2 DNS for the app and Keycloak

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: dns-egress
  namespace: itsm
spec:
  podSelector:
    matchExpressions:
      - { key: app, operator: In, values: [itsm-demo, keycloak] }
  policyTypes: [Egress]
  egress:
    - to:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: kube-system }
          podSelector:
            matchLabels: { k8s-app: kube-dns }
      ports:
        - { protocol: UDP, port: 53 }
        - { protocol: TCP, port: 53 }
```

- `matchExpressions` with `In` selects several apps in one policy. Postgres is
  left out: it resolves no names.
- TCP 53 as well as UDP: DNS falls back to TCP for large answers.
- The pod sends to the `kube-dns` Service IP (`10.96.0.10`); after kube-proxy's
  DNAT the policy sees the CoreDNS pod, which the selector matches.

### N5.3 The app

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: itsm-demo-egress
  namespace: itsm
spec:
  podSelector:
    matchLabels: { app: itsm-demo }
  policyTypes: [Egress]
  egress:
    - to:
        - podSelector: { matchLabels: { app: postgres } }
      ports:
        - { protocol: TCP, port: 5432 }
    - to:
        - podSelector: { matchLabels: { app: keycloak } }
      ports:
        - { protocol: TCP, port: 8080 }
    - to:
        - namespaceSelector:
            matchLabels: { kubernetes.io/metadata.name: ingress-nginx }
          podSelector:
            matchLabels: { app.kubernetes.io/name: ingress-nginx }
      ports:
        - { protocol: TCP, port: 80 }
```

Three separate rules (three `- to:`), each with its own port. One rule with all
three destinations and all three ports would also allow app → postgres:80 or
app → ingress:5432. Ports are numbers here: a named port in an egress rule refers
to the **destination** pod's port names, which is easy to misread.

### N5.4 Keycloak

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: keycloak-egress
  namespace: itsm
spec:
  podSelector:
    matchLabels: { app: keycloak }
  policyTypes: [Egress]
  egress:
    - to:
        - podSelector: { matchLabels: { app: postgres } }
      ports:
        - { protocol: TCP, port: 5432 }
```

Postgres gets no egress policy: `default-deny-egress` alone applies to it.

### N5.5 Check

Apply (`kubectl apply -k k8s`), then:

1. **Everything still works**, including startup (init containers, Flyway,
   Keycloak's DB connection, the app's OIDC discovery):

   ```powershell
   kubectl rollout restart deploy/keycloak -n itsm
   kubectl rollout status deploy/keycloak -n itsm
   kubectl rollout restart deploy/itsm-demo -n itsm
   kubectl rollout status deploy/itsm-demo -n itsm
   ```

   Then log in at `http://itsm.itsm.test/itsm-demo/` and open a ticket.

2. **A pod with the app's label**: allowed destinations work, the rest doesn't.
   `kubectl run` can't set `hostAliases`, so the Keycloak call goes to the node IP
   with the host name as header (same path as the app's call):

   ```powershell
   kubectl run np-test -n itsm --labels=app=itsm-demo --rm -it --image=busybox:1.36 --restart=Never -- sh
   ```

   In the pod:

   ```sh
   nslookup postgres                          # resolves
   nc -zv -w 3 postgres 5432                  # open
   wget -q -T 3 -O- --header 'Host: keycloak.itsm.test' http://192.168.49.2/realms/itsm | head -c 80; echo   # realm JSON
   nc -zv -w 3 keycloak 9000                  # timed out (management port not allowed)
   wget -q -T 3 -O- http://example.com        # resolves, then "download timed out"
   exit
   ```

3. **A pod with Postgres' label** gets nowhere, not even DNS:

   ```powershell
   kubectl run np-test -n itsm --labels=app=postgres --rm -it --image=busybox:1.36 --restart=Never -- nslookup -timeout=3 postgres
   ```

   Expected: `connection timed out; no servers could be reached`.

### Experiment: `ipBlock` to the node IP

To see the DNAT effect, temporarily replace the ingress controller rule in
`itsm-demo-egress` with what the app's configuration suggests:

```yaml
    - to:
        - ipBlock: { cidr: 192.168.49.2/32 }
      ports:
        - { protocol: TCP, port: 80 }
```

Apply, and repeat the `wget ... http://192.168.49.2/...` from check 2: it times
out, although the rule names exactly that IP and port. By the time Calico checks
the policy, the destination is the ingress controller pod. Put the pod rule back
and apply again.

Where `ipBlock` with the node IP **is** right: for destinations that really are
the node, such as the API server (`hostNetwork`, `192.168.49.2:8443`), if a pod
ever needs to call the Kubernetes API.

## Compose

Compose has no NetworkPolicies, only networks: containers on the same network can
reach each other, and nothing else can reach them except through published ports.
The project's default network holds only postgres, keycloak and the app, which all
need each other, so separate networks wouldn't change anything here. The opening
in Compose is the published port `5433:5432`: anything on the PC can connect to
Postgres there. Remove that `ports:` mapping (or bind it to `127.0.0.1:5433:5432`)
if no local tool needs it.
