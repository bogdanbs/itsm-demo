# Security setup: credential store and secrets

Notes for keeping the database password out of plain sight. They use placeholders
such as `<store-password>`; real values never go into this file or into git.

Plan:

- **A. Elytron credential store:** WildFly reads the DB password from an encrypted
  store instead of an environment variable. Mainly a learning exercise: see
  [What the credential store protects](#what-the-credential-store-protects).
- **B. Secrets out of git:** no plaintext passwords in the repository.
- **C. RBAC:** restrict who can read Secrets and exec into pods.
- **D. Rotate the DB password:** the old one is in the git history.

---

## A. Elytron credential store

### How it fits together

```
secrets-local/itsm-cs.cs          store file, created with elytron-tool (not in git)
        │
        ├─ Kubernetes: Secret itsm-credstore ──► mounted at <config-dir>/credstore/itsm-cs.cs
        │              key store-password    ──► env CS_PASSWORD
        │
        └─ Compose:    bind mount            ──► <config-dir>/credstore/itsm-cs.cs
                       .env ITSM_CS_PASSWORD ──► env CS_PASSWORD

configure.cli (image build):
  credential-store itsm-cs  = credstore/itsm-cs.cs relative to jboss.server.config.dir, password ${env.CS_PASSWORD}
  datasource ItsmDS         = credential-reference {store=itsm-cs, alias=db-password}
```

The image contains only the configuration, never the store or its password. Both
come in at runtime, like the `${env.DB_*}` values.

### A1. Create the store file

Add to `.gitignore`:

```
secrets-local/
.env
```

Create the store with `elytron-tool.sh` from the WildFly image (PowerShell, in the
project root):

```powershell
docker run --rm -v "${PWD}/secrets-local:/work" quay.io/wildfly/wildfly:42.0.0.Final-jdk21 `
  /opt/jboss/wildfly/bin/elytron-tool.sh credential-store --create `
  --location /work/itsm-cs.cs --password "<store-password>" `
  --add db-password --secret "<db-password>"
```

Check it:

```powershell
docker run --rm -v "${PWD}/secrets-local:/work" quay.io/wildfly/wildfly:42.0.0.Final-jdk21 `
  /opt/jboss/wildfly/bin/elytron-tool.sh credential-store `
  --location /work/itsm-cs.cs --password "<store-password>" --aliases
```

It should list `db-password`.

- Aliases are lower-cased by Elytron: always use lowercase.
- Kubernetes and Compose each get their own store with their own values:
  `../secrets-local/itsm-cs.cs` (Kubernetes, DB password from the `itsm-db` Secret) and
  `secrets-local/compose/itsm-cs.cs` (Compose, DB password = `ITSM_DB_PASSWORD`).
  Same command, with `--location /work/compose/itsm-cs.cs` and different passwords.
- For Compose, create the store from the values in `.env` so the two can't differ
  (a mistyped password gives `Keystore was tampered with, or password was incorrect`
  when WildFly starts):

  ```powershell
  docker run --rm --env-file .env -v "${PWD}/secrets-local:/work" quay.io/wildfly/wildfly:42.0.0.Final-jdk21 `
    sh -c '/opt/jboss/wildfly/bin/elytron-tool.sh credential-store --create --location /work/compose/itsm-cs.cs --password "$ITSM_CS_PASSWORD" --add db-password --secret "$ITSM_DB_PASSWORD"'
  ```

  Single quotes keep PowerShell from expanding `$ITSM_...`; the shell in the
  container fills them in. Delete an existing store file first.
- The store's contents are encrypted with a key derived from the store password.
  The file alone is useless; the file plus the store password reveals everything.

### A2. Kubernetes: Secret with the store and its password

```powershell
kubectl create secret generic itsm-credstore -n itsm `
  --from-file=itsm-cs.cs=secrets-local/itsm-cs.cs `
  --from-literal=store-password="<store-password>"
```

Created with `kubectl`, not as a manifest under `k8s/`, so it never lands in git.

### A3. Kubernetes: mount it in the Deployment (`k8s/20-app.yaml`)

In the `wildfly` container, add to the existing `env` list:

```yaml
            - name: CS_PASSWORD
              valueFrom:
                secretKeyRef: { name: itsm-credstore, key: store-password }
```

and to the container:

```yaml
          volumeMounts:
            - name: credstore
              mountPath: /opt/jboss/wildfly/standalone/configuration/credstore
              readOnly: true
```

At pod level, next to `containers`:

```yaml
      volumes:
        - name: credstore
          secret:
            secretName: itsm-credstore
            items:
              - { key: itsm-cs.cs, path: itsm-cs.cs }   # only the file, not the password
```

Stop passing the plaintext DB password to WildFly. It no longer reads `DB_PASSWORD`,
but `envFrom: itsm-db` still puts it into the container's environment, right next
to the store. Remove the `envFrom` block from the `wildfly` container and add only
the two values it needs to the `env` list:

```yaml
            - name: DB_NAME
              valueFrom: { secretKeyRef: { name: itsm-db, key: DB_NAME } }
            - name: DB_USER
              valueFrom: { secretKeyRef: { name: itsm-db, key: DB_USER } }
```

The `wait-postgres` init container may keep its `envFrom: itsm-db` (it exits
right after Postgres is up), or get the same two entries for consistency.

### A4. WildFly configuration (`docker/configure.cli`)

Before `data-source add`:

```
/subsystem=elytron/credential-store=itsm-cs:add(path=credstore/itsm-cs.cs, relative-to=jboss.server.config.dir, credential-reference={clear-text=${env.CS_PASSWORD}}, modifiable=false)
```

`modifiable=false` because the store is mounted read-only.

In `data-source add`, replace `--password=${env.DB_PASSWORD:itsm}` with:

```
--credential-reference={store=itsm-cs, alias=db-password}
```

#### Build-time pitfall: Elytron opens the store during the image build

The CLI runs in `embed-server` during the image build, and Elytron starts its
services even there (management security depends on them). So adding the store
at build time needs a store that can actually be opened:

- without `CS_PASSWORD`: `WFLYCTL0211: Cannot resolve expression '${env.CS_PASSWORD}'`
- without a store file: `ELY09518: Automatic storage creation for the Credential Store is disabled`

Fix in the `Dockerfile`: create a throwaway store with a dummy password, run the
CLI against it, and delete it again in the same layer:

```dockerfile
RUN CS_DIR=/opt/jboss/wildfly/standalone/configuration/credstore \
 && /opt/jboss/wildfly/bin/elytron-tool.sh credential-store --create \
      --location "$CS_DIR/itsm-cs.cs" --password build-only \
      --add db-password --secret build-only \
 && CS_PASSWORD=build-only /opt/jboss/wildfly/bin/jboss-cli.sh --file=/tmp/configure.cli \
 && rm -rf "$CS_DIR" \
           /opt/jboss/wildfly/standalone/configuration/standalone_xml_history \
           /opt/jboss/wildfly/standalone/data \
           /opt/jboss/wildfly/standalone/log
```

- The store lives under the WildFly config dir (not `/etc/...`) because the build
  runs as user `jboss`, which can write there.
- `standalone.xml` keeps only the expression `${env.CS_PASSWORD}`; neither the dummy
  store nor the dummy password ends up in the image. At runtime the mounted store
  and the real `CS_PASSWORD` take their place.
- No default in the expression (`${env.CS_PASSWORD:x}`): a missing variable at
  runtime should fail loudly, not silently try the default.

### A5. Compose (`docker-compose.yml`)

The `itsm-service` currently sets `DB_URL` and `DB_USERNAME`, which `configure.cli`
does not read (it reads `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`). With the store:

```yaml
  itsm-service:
    environment:
      DB_HOST: postgres
      DB_PORT: "5432"
      DB_NAME: itsm_db
      DB_USER: itsm_user
      CS_PASSWORD: ${ITSM_CS_PASSWORD:?set ITSM_CS_PASSWORD in .env}
      OIDC_PROVIDER_URL: http://keycloak.itsm.test/realms/itsm
    volumes:
      - ./secrets-local/compose/itsm-cs.cs:/opt/jboss/wildfly/standalone/configuration/credstore/itsm-cs.cs:ro
```

`.env` in the project root, a **file** (gitignored):

```
ITSM_DB_PASSWORD=<db-password>
ITSM_CS_PASSWORD=<store-password>
```

- `ITSM_DB_PASSWORD` is used by the `postgres` service to set `itsm_user`'s password.
  It must equal the `db-password` value in the store.
- Postgres applies `POSTGRES_PASSWORD` only when it initializes an empty data
  directory (`./data/postgres`). To change the password of an existing database,
  run `ALTER USER itsm_user PASSWORD '...'` or delete `./data/postgres`.
- In `.gitignore`, write `.env` or `/.env`, not `/.env/`: a trailing slash only
  matches directories, so the `.env` file would not be ignored.

Why `.env` is needed at all: the store password is the key that opens the store, so
it can't be kept inside the store; it has to come from outside. And Postgres can't
read an Elytron store, so it needs `ITSM_DB_PASSWORD` directly. `.env` is simply the
place for both values that stays out of git; writing them into `docker-compose.yml`
would commit them.

### A6. Build, deploy, verify

```powershell
mvn clean package
minikube image build -t itsm-demo:0.1.0 .
kubectl apply -f k8s/20-app.yaml
kubectl rollout restart deploy/itsm-demo -n itsm   # the tag doesn't change: apply alone won't pick up a rebuilt image
kubectl get pods -n itsm -w
```

Check that the build actually succeeded (look for `WFLYCTL` errors in the
`minikube image build` output). A failed build leaves the old image in place,
and the pod then starts fine without the store.

Check that WildFly really uses the store:

```powershell
kubectl exec -n itsm deploy/itsm-demo -c wildfly '--' /opt/jboss/wildfly/bin/jboss-cli.sh --connect --commands="/subsystem=elytron/credential-store=itsm-cs:read-aliases(),/subsystem=datasources/data-source=ItsmDS:read-attribute(name=credential-reference)"
```

Expected: `["db-password"]` and `{"store" => "itsm-cs", "alias" => "db-password"}`.

- The pod turns Ready: `/api/health/ready` checks the DB connection. With the
  check above passing, this proves the password came from the store.
- No Elytron errors: `kubectl logs -n itsm deploy/itsm-demo -c wildfly | Select-String -Pattern "credential|ELY"`

### Changing a value in the store

```powershell
# remove and re-add the alias (same docker run prefix as in A1)
... credential-store --location /work/itsm-cs.cs --password "<store-password>" --remove db-password
... credential-store --location /work/itsm-cs.cs --password "<store-password>" --add db-password --secret "<new-db-password>"

# replace the Secret and restart the pod
kubectl create secret generic itsm-credstore -n itsm --from-file=itsm-cs.cs=secrets-local/itsm-cs.cs --from-literal=store-password="<store-password>" --dry-run=client -o yaml | kubectl apply -f -
kubectl rollout restart deploy/itsm-demo -n itsm
```

### Running WildFly CLI commands in the pod

For trying things out only: changes are lost when the pod restarts.

```powershell
kubectl exec -it -n itsm deploy/itsm-demo -c wildfly '--' /opt/jboss/wildfly/bin/jboss-cli.sh --connect
```

`'--'` is quoted because a bare `--` was dropped by the old `kubectl` function in
the Windows PowerShell 5.1 profile. With the real `kubectl.exe` and PowerShell 7 a
bare `--` works too; the quoted form works everywhere. See
[windows-shell.md](windows-shell.md).

### What the credential store protects

WildFly needs the store file and the store password at startup, and in Kubernetes
both come from Secrets in the same namespace. Anyone who can read Secrets there
can open the store; anyone who can `kubectl exec` into the pod can read the values
anyway. So in Kubernetes the store is obfuscation, not protection against people
with namespace access. That protection comes from B and C.

It becomes real protection when the store password comes from outside that trust
boundary, e.g. Elytron's `{EXT}`/`{CMD}` credential reference fetching it from a
KMS at startup.

### A7. Exercise: get the DB password with namespace access only ✅

Played as an attacker with `kubectl` access to the namespace `itsm` (PowerShell 7):

| Way | Commands | Needs | Result |
|---|---|---|---|
| 1. Secret directly | `kubectl get secret itsm-db -n itsm -o json`, decode `data.DB_PASSWORD` (base64) | `get secrets` | plaintext DB password |
| 2. Container environment | `kubectl exec -n itsm deploy/postgres '--' printenv POSTGRES_PASSWORD` | `pods/exec` | plaintext DB password |
| 3. Take the store | decode `data.itsm-cs.cs` and `data.store-password` of `itsm-credstore`, open with `elytron-tool.sh ... --aliases` | `get secrets` | store + key: everything WildFly has |

Decoding in PowerShell:

```powershell
$s = kubectl get secret itsm-db -n itsm -o json | ConvertFrom-Json
[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($s.data.DB_PASSWORD))
$cs = kubectl get secret itsm-credstore -n itsm -o json | ConvertFrom-Json
[IO.File]::WriteAllBytes("$PWD\secrets-local\stolen-cs.cs", [Convert]::FromBase64String($cs.data.'itsm-cs.cs'))   # binary file
```

Findings:

- **The store made only way 3 harder, and only a little.** Ways 1 and 2 bypass
  it completely, because Postgres still gets the plaintext password from `itsm-db`.
  `elytron-tool` doesn't print secret values, but a few lines of Java against the
  Elytron API do: whoever has the store and its password has what WildFly has.
- **Permissions overlap more than the table suggests.** `pods/exec` alone is enough
  for way 3 as well: `cat` the mounted store, `printenv CS_PASSWORD`. And
  `create pods` alone is enough for everything: a new pod can mount or reference
  any Secret in its namespace, without `get secrets`. RBAC (C) has to restrict
  `get`/`list`/`watch` on `secrets`, `create` on `pods/exec`, and `create` on
  `pods` and on workloads (deployments, jobs, ...).
- **Postgres needs the plaintext password only once.** `POSTGRES_PASSWORD` is used
  only when the data directory is empty; Postgres then stores a SCRAM hash and never
  needs the plaintext again (the image skips the check for an initialized database).
  `POSTGRES_PASSWORD_FILE` reads it from a mounted file instead of an env var, but
  the file still holds the plaintext and comes from a Secret. "Encoding" it doesn't
  help: Postgres must be able to read it, so anyone with the same access can too.
  Removing it from the namespace after the first start would leave only the store,
  whose key is in the same namespace; truly getting it out needs a key from
  outside (KMS / vault).
- Conclusion: in this setup, **who may read Secrets, exec into pods and create
  pods** decides who can get the password. That is step C.

---

## B. Secrets out of git

The `itsm-db` Secret used to be defined in `k8s/10-postgres.yaml` with the DB
password in plaintext (`stringData`). That definition is removed; the Secret is
now created with `kubectl`, like `itsm-credstore`:

```powershell
kubectl create secret generic itsm-db -n itsm `
  --from-literal=DB_NAME=itsm `
  --from-literal=DB_USER=itsm `
  --from-literal=DB_PASSWORD="<db-password>"
```

The Secret is still needed, by:

| Who | Uses |
|---|---|
| Postgres (`k8s/10-postgres.yaml`) | `DB_NAME`, `DB_USER`, `DB_PASSWORD` → `POSTGRES_*` (Postgres must know the password to check it) |
| `wait-postgres` init container (`k8s/20-app.yaml`) | `DB_USER`, `DB_NAME` for `pg_isready` |
| WildFly (`k8s/20-app.yaml`) | `DB_NAME`, `DB_USER`; the password comes from the credential store |

Notes:

- `kubectl apply` never deletes objects that are missing from a file, so removing
  the definition did not remove the Secret from the cluster. On a fresh cluster
  (or after deleting the namespace), create `itsm-db` and `itsm-credstore` before
  applying `k8s/10-postgres.yaml` and `k8s/20-app.yaml`.
- To change a value: same command with `--dry-run=client -o yaml | kubectl apply -f -`.
  Postgres applies `POSTGRES_PASSWORD` only when it initializes an empty data
  directory; for an existing database the password must also be changed with
  `ALTER USER` (see D).
- The first `kubectl apply` on a Secret created with `kubectl create` warns:
  `missing the kubectl.kubernetes.io/last-applied-configuration annotation`.
  Harmless: `kubectl create` doesn't set that annotation, `apply` adds it, and the
  next `apply` is quiet. Note that the annotation holds a copy of everything
  applied, Secret data included (base64): readable with the same `get secrets`
  permission as the data itself, so no new exposure, but it shows up in
  `kubectl get secret ... -o yaml`. `kubectl apply --server-side` avoids the
  annotation (it tracks ownership in `managedFields`, without values).
- Still open: the old password is in the git history (D). Optional next step:
  keep the Secrets in git encrypted (SOPS + age, or Sealed Secrets) instead of
  creating them by hand.

## C. RBAC

Goal: an identity for day-to-day work in the namespace that can look at everything
it needs (pods, logs, events, deployments) but can't get at the passwords by any
of the ways from A7.

### What has to be denied, and why

| Permission | Why it gives away secrets |
|---|---|
| `get`, `list`, `watch` on `secrets` | `list` and `watch` return the full contents too, not only names |
| `create` on `pods/exec` (also `pods/attach`) | read env vars and mounted files in the container |
| `create` on `pods` | a new pod can mount or reference any Secret in the namespace |
| `create`/`update`/`patch` on `deployments`, `replicasets`, `statefulsets`, `daemonsets`, `jobs`, `cronjobs` | they create pods: same as above. `kubectl rollout restart` is a `patch` |
| `update`/`patch` on `pods/ephemeralcontainers` | `kubectl debug` adds a container to a running pod |
| `create` on `pods/portforward` | not a secret leak by itself, but direct access to Postgres (port 5432) |

Allowed: reading pods, logs, events, services, configmaps, deployments, ingresses,
and deleting pods (the ReplicaSet recreates them from the unchanged template, so
it can't be used to mount anything new).

Configmaps are readable, which is fine only because they hold no passwords: one
more reason why the realm file no longer contains any (2e).

Kubernetes' built-in ClusterRole `view` is close to this (it excludes secrets and
exec); the own Role below is written out to see what each rule does.

### C1. ServiceAccount, Role and RoleBinding (`k8s/50-rbac.yaml`) ✅

No secrets in this file, so it belongs in git.

```yaml
apiVersion: v1
kind: ServiceAccount
metadata:
  name: itsm-developer
  namespace: itsm
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: itsm-developer
  namespace: itsm
rules:
  - apiGroups: [""]
    resources: [pods, pods/log, services, endpoints, configmaps, events, persistentvolumeclaims]
    verbs: [get, list, watch]
  - apiGroups: [""]
    resources: [pods]
    verbs: [delete]
  - apiGroups: [apps]
    resources: [deployments, replicasets]
    verbs: [get, list, watch]
  - apiGroups: [networking.k8s.io]
    resources: [ingresses]
    verbs: [get, list, watch]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: itsm-developer
  namespace: itsm
subjects:
  - kind: ServiceAccount
    name: itsm-developer
    namespace: itsm
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: itsm-developer
```

RBAC only adds permissions: whatever isn't listed is denied. A Role and RoleBinding
apply to one namespace; ClusterRole/ClusterRoleBinding would apply cluster-wide.

```powershell
kubectl apply -f k8s/50-rbac.yaml
```

A ServiceAccount is the simplest identity on minikube. Real people are usually
users from client certificates or an identity provider (OIDC); the RoleBinding then
names `kind: User` instead. The rules stay the same.

### C2. Test with impersonation ✅

`--as` makes the request as another identity (your own admin access allows that):

```powershell
$dev = 'system:serviceaccount:itsm:itsm-developer'
kubectl auth can-i get secrets -n itsm --as=$dev          # no
kubectl auth can-i list secrets -n itsm --as=$dev         # no
kubectl auth can-i create pods/exec -n itsm --as=$dev     # no
kubectl auth can-i create pods -n itsm --as=$dev          # no
kubectl auth can-i patch deployments -n itsm --as=$dev    # no
kubectl auth can-i get pods/log -n itsm --as=$dev         # yes
kubectl auth can-i --list -n itsm --as=$dev               # everything it may do
```

Then repeat the ways from A7 as this identity:

```powershell
kubectl get secret itsm-db -n itsm --as=$dev                                     # Forbidden
kubectl exec -n itsm deploy/postgres --as=$dev '--' printenv POSTGRES_PASSWORD   # Forbidden
kubectl logs -n itsm deploy/itsm-demo -c wildfly --tail=5 --as=$dev              # works
```

### C3. Optional: a kubeconfig context for the developer identity ✅

To actually work as this identity instead of adding `--as` everywhere:

```powershell
$token = kubectl create token itsm-developer -n itsm --duration=8h
kubectl config set-credentials itsm-developer --token=$token
kubectl config set-context itsm-dev --cluster=minikube --user=itsm-developer --namespace=itsm
kubectl config use-context itsm-dev      # work as developer
kubectl config use-context minikube      # back to admin
```

The token expires after the given duration (`Unauthorized`, not `Forbidden`);
create a new one with the same first two commands.

- `use-context` switches the identity for everything that reads `~/.kube/config`:
  all terminals and tools. Forgetting to switch back makes deploys fail with
  `Forbidden`. `kubectl config current-context` shows which identity is active.
- Single command as developer without switching: `kubectl --context itsm-dev get pods`.
- `kubectl auth whoami` shows who you are.
- The token is stored in plaintext in `~/.kube/config`, like the admin certificate.

### What RBAC doesn't cover

- Anyone with admin access (your `minikube` context, `cluster-admin`) still sees
  everything. The point is to use it only when needed.
- Anyone who can read etcd or its backups reads the Secrets unencrypted, unless
  encryption at rest is configured on the API server.
- Logs are readable: the app must never log passwords.

## D. Rotate the DB password

Removing a password from the files doesn't remove it from git: every earlier
commit still contains it, and so does every clone (here also GitHub). Rewriting
the history is possible but doesn't reach existing clones. The reliable fix is to
**change the password**, so the leaked value is worthless.

Leaked in this repository's history, and their status:

| Value | Where it was | Still in use? |
|---|---|---|
| Kubernetes DB password | `k8s/10-postgres.yaml` (`stringData`) | yes: rotate |
| `demo` user password | realm file (`users`) | yes, in the Kubernetes user file: rotate |
| Compose default DB password | `docker-compose.yml` (`${...:-default}`) | no, `.env` sets another one |

Check without printing the current value, e.g.:

```powershell
$s = kubectl get secret itsm-db -n itsm -o json | ConvertFrom-Json
[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($s.data.DB_PASSWORD)) -eq '<old-password>'
```

### D1. Where the DB password lives

1. In Postgres itself, as a SCRAM hash. `POSTGRES_PASSWORD` no longer changes it
   (the database already exists); only `ALTER USER` does.
2. In the `itsm-db` Secret (`DB_PASSWORD`): for Postgres, only used when a new
   database is initialized. Must still be updated, or a fresh setup gets the old one.
3. In the Kubernetes credential store (`db-password`) and with it in the
   `itsm-credstore` Secret: what WildFly uses.

WildFly reads the store once at startup, and Postgres checks the password only when
a connection is opened. Existing pooled connections keep working after
`ALTER USER`; new ones need the new password, i.e. a restarted WildFly.

### D2. Order ✅

Generate a new password, e.g.
`[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))`.

1. **Store (local):** replace `db-password` in `../secrets-local/itsm-cs.cs`
   (`--remove`, then `--add`, see "Changing a value in the store" in A). With the
   new password read into `$pw` first (see step 3) and the store password in
   `$cspw`, from the project root:

   ```powershell
   docker run --rm -e NEW_PW=$pw -e CS_PW=$cspw -v "${PWD}/secrets-local:/work" quay.io/wildfly/wildfly:42.0.0.Final-jdk21 `
     sh -c 'T=/opt/jboss/wildfly/bin/elytron-tool.sh; S=/work/itsm-cs.cs; $T credential-store --location $S --password "$CS_PW" --remove db-password && $T credential-store --location $S --password "$CS_PW" --add db-password --secret "$NEW_PW"'
   ```
2. **`itsm-credstore` Secret:** recreate from the changed file. The running WildFly
   keeps the old value in memory, so nothing changes yet.
3. **`itsm-db` Secret:** change only the one key with a patch. `stringData` takes
   the plain value; Kubernetes stores it base64-encoded in `data`, and the other
   keys stay as they are:

   ```powershell
   $pw = Read-Host -AsSecureString 'New DB password' | ConvertFrom-SecureString -AsPlainText
   $patch = @{ stringData = @{ DB_PASSWORD = $pw } } | ConvertTo-Json -Compress
   kubectl patch secret itsm-db -n itsm --type merge -p $patch
   ```

   `Read-Host -AsSecureString` keeps the password out of the PowerShell history
   (which is saved to disk); `ConvertTo-Json` takes care of quotes and special
   characters. Keep `$pw` in the session for steps 1 and 3, then `Remove-Variable pw`.

   Alternative: recreate the whole Secret with the command from B plus
   `--dry-run=client -o yaml | kubectl apply -f -`. It must list **all** keys
   (`DB_NAME`, `DB_USER`, `DB_PASSWORD`): keys missing from the command are removed.
   The first `apply` on a Secret made with `kubectl create` prints a warning about a
   missing `last-applied-configuration` annotation; harmless, `apply` adds it.

   Check: `kubectl get secret itsm-db -n itsm -o json | ConvertFrom-Json` and compare
   the decoded `data.DB_PASSWORD` with `-eq $pw`.
4. **Postgres:**

   ```powershell
   kubectl exec -it -n itsm deploy/postgres '--' sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
   ```

   then in `psql`: `\password itsm` (prompts twice; the password doesn't end up in
   the shell history or in Postgres' log, unlike `ALTER USER ... PASSWORD '...'`).
   `\q` to quit.
5. **WildFly right away:** `kubectl rollout restart deploy/itsm-demo -n itsm`. The new
   pod reads the new store; the old one keeps serving with its open connections until
   the new one is Ready.

### D3. Verify ✅

- The new pod becomes Ready (`/ready` opens a DB connection).
- The old password no longer works:

  ```powershell
  kubectl exec -n itsm deploy/postgres '--' sh -c 'PGPASSWORD="<old-password>" psql -h "$(hostname -i)" -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "select 1"'
  ```

  Expected: `password authentication failed`. The same command with the new
  password returns `1`.

  `-h "$(hostname -i)"` connects through the pod's own IP. Inside the container,
  the Postgres image trusts every local connection **without any password check**:
  the socket, but also `127.0.0.1` and `::1` (`pg_hba.conf`: `trust`). Only other
  addresses fall through to `host all all all scram-sha-256`. So a test via
  `localhost`/`127.0.0.1` succeeds with any password and proves nothing. Look at
  the rules: `kubectl exec -n itsm deploy/postgres '--' sh -c 'grep -v "^#" "$PGDATA/pg_hba.conf"'`.

### D4. `demo` user password ✅

Change the password in `secrets-local/keycloak/itsm-users-0.json`, recreate the
`keycloak-users` Secret, and either re-import (delete realm, restart Keycloak, see
2c/2e) or set the same new password directly in the admin console (Users → demo →
Credentials → Reset password, not temporary). The admin console is quicker and
keeps the realm; the file must match anyway for the next re-import.
