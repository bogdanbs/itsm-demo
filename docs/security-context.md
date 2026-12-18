# Pod securityContext

Before: the containers run with the container runtime's defaults. Postgres starts
as **root**. Every container keeps the default Linux capabilities (`CHOWN`,
`SETUID`, `NET_RAW`, …), can gain privileges via setuid binaries, has no seccomp
filter, may write anywhere in its image filesystem, and gets a ServiceAccount token
mounted that none of them uses.

After: every container runs as a non-root user, without capabilities, without
privilege escalation, with the runtime's default seccomp profile, and without an
API token. As far as the software allows, the image filesystem is read-only.

Done in two stages: S1–S3 are settings every container tolerates. S4
(`readOnlyRootFilesystem`) needs to know where each program writes.

## What runs as whom

| Pod | Container | Image user | Note |
|---|---|---|---|
| postgres | postgres | none → **root** | entrypoint switches to `postgres` (uid 70) itself; as uid 70 from the start it skips that step |
| itsm-demo | wait-postgres (init) | none → **root** | `postgres:16-alpine`, only runs `pg_isready` |
| itsm-demo | wait-keycloak (init) | none → **root** | `busybox`, only runs `wget` |
| itsm-demo | wildfly | `jboss` (a **name**; uid 1000) | |
| keycloak | keycloak | `1000` | |

Checked with `minikube ssh -- sudo crictl inspecti <image>` (field `"User"`).

## S1. Pod level: non-root, seccomp, no API token

Each Deployment's pod spec (`spec.template.spec`) gets:

```yaml
      automountServiceAccountToken: false
      securityContext:
        runAsNonRoot: true
        seccompProfile: { type: RuntimeDefault }
```

plus the user where the image doesn't provide a usable one:

- **postgres**: `runAsUser: 70` and `runAsGroup: 70` (the `postgres` user of the
  image; the existing data directory belongs to it).
- **itsm-demo**: `runAsUser: 1000`. The image user is the *name* `jboss`. The
  kubelet can't check whether a name is root, and refuses to start the pod with
  `runAsNonRoot: true` (`image has non-numeric user (jboss), cannot verify user is
  non-root`). Set at pod level, it also applies to both init containers, which
  would otherwise run as root. Leave `runAsGroup` unset: WildFly's files belong
  to group `root` with group write permission, and gid 0 is not "running as root"
  (only the uid counts).
- **keycloak**: nothing more; the image user is already the number `1000`.

What each setting does:

- `runAsNonRoot`: the kubelet refuses to start a container whose user is uid 0.
  It's a check, not a change: the user comes from `runAsUser` or the image.
- `seccompProfile: RuntimeDefault`: containerd's default seccomp filter blocks
  about 40 rarely needed system calls (kernel module loading, `mount`, `reboot`,
  `ptrace` on other processes, …). Without this setting, Kubernetes runs pods
  **unconfined** (unless the kubelet has `seccompDefault: true`, which this one
  doesn't). Here the processes already show `Seccomp: 2` before S1, but that
  filter comes from outside the cluster: even the minikube node's own PID 1 has
  it (Docker Desktop's layer; the node container itself is `seccomp=unconfined`).
  A real node wouldn't have it, so the pod brings its own. Visible as
  `Seccomp_filters: 1` before and `2` after.
- `automountServiceAccountToken: false`: no token under
  `/run/secrets/kubernetes.io/serviceaccount`. None of the three talks to the
  Kubernetes API, so a stolen token would only help an attacker. (The egress
  policies block the API anyway; this removes the credential as well.)

## S2. Container level: no privilege escalation, no capabilities

Every container, **including init containers** (`initContainers` and
`containers` each have their own list):

```yaml
          securityContext:
            allowPrivilegeEscalation: false
            capabilities: { drop: [ALL] }
```

- `allowPrivilegeEscalation: false` sets the kernel's `no_new_privs` flag: setuid
  binaries such as `su` or `sudo` can't raise privileges.
- `capabilities: drop: [ALL]`: a non-root process has no effective capabilities
  anyway, but the bounding set still allows gaining them (for example via a file
  capability). Dropping all removes even that. None of the containers needs one:
  ports 8080, 9000 and 5432 are above 1024.

## S3. Apply and check

```powershell
kubectl apply -k k8s
kubectl get pods -n itsm -w
```

If a pod doesn't start, the reason is in `kubectl describe pod` (events:
`CreateContainerConfigError`, for example the non-numeric user) or in the logs
(`permission denied`).

Check what each container really got:

```powershell
foreach ($d in 'postgres','itsm-demo','keycloak') {
  kubectl exec -n itsm deploy/$d -- sh -c 'id; grep -E "^(CapEff|CapBnd|NoNewPrivs|Seccomp_filters):" /proc/1/status; ls /run/secrets/kubernetes.io 2>&1'
}
```

Expected for each: a uid other than 0, `CapEff` and `CapBnd`
`0000000000000000`, `NoNewPrivs: 1`, `Seccomp_filters: 2` (see S1), and `No such
file or directory` for the token.

Before S1 (measured): uids 70/1000/1000 (Postgres' PID 1 already runs as
`postgres`; only its entrypoint started as root), `CapBnd: 00000000a80425fb`
(the default capabilities), `NoNewPrivs: 0`, `Seccomp_filters: 1`.

Then the usual: log in, open a ticket, and restart the app once
(`kubectl rollout restart deploy/itsm-demo -n itsm`) so the init containers run
under the new settings.

## S4. Read-only root filesystem

`readOnlyRootFilesystem: true` makes the image filesystem read-only. Everything a
program writes then has to go to a volume (an `emptyDir` for scratch data). It
prevents an attacker from changing the program or dropping tools into the image
filesystem.

What the containers write: the container runtime keeps all changes to the image
filesystem in the container's overlay "upper" directory. Listing it shows exactly
what a running container wrote (here after a normal start and a login):

| Container | Writes to | Possible fix |
|---|---|---|
| postgres | `/run/postgresql` (socket, lock file) | `emptyDir` at `/run/postgresql` |
| wildfly | `standalone/data`, `standalone/tmp`, `standalone/log`, `/tmp` | `emptyDir` each |
| wildfly | `standalone/configuration` (`standalone_xml_history/`, `logging.properties`) | directory also contains the server configuration from the image: an `emptyDir` would hide it |
| wildfly | `standalone/deployments` (marker file `itsm-demo.war.deployed`) | directory also contains the WAR: same problem |
| keycloak | `/opt/keycloak/lib` (about 150 MB, every start), `/opt/keycloak/data`, `/tmp` | see below |

- **Postgres** is simple: one `emptyDir`.
- **WildFly**: four `emptyDir`s, plus a way for the two directories that hold
  both image content and runtime files. Common approach: an init container from
  the same image copies `configuration/` and `deployments/` into `emptyDir`s,
  which then replace the originals.
- **Keycloak** in `start-dev` mode builds itself at every start (the Quarkus
  "augmentation", `kc.sh build`) and writes the result into `/opt/keycloak/lib`.
  A read-only root filesystem needs a custom image where that build ran at image
  build time, started with `start --optimized`: production mode, a topic of its
  own. Until then Keycloak gets S1–S2 but not S4.

How the list was made (in the minikube node; `<name>` = container name):

```sh
id=$(sudo crictl ps --name '^<name>$' -q | head -1)
up=$(awk -v id="$id" '$2 ~ id && $3=="overlay" {print $4}' /proc/mounts | tr , '\n' | grep '^upperdir=' | cut -d= -f2)
sudo find "$up" -maxdepth 5
```

### S4.1 Postgres

`k8s/10-postgres.yaml`, container `postgres`:

```yaml
          securityContext:
            allowPrivilegeEscalation: false
            capabilities: { drop: [ALL] }
            readOnlyRootFilesystem: true
          volumeMounts:
            - name: data
              mountPath: /var/lib/postgresql/data
            - name: init
              mountPath: /docker-entrypoint-initdb.d
              readOnly: true
            - name: run
              mountPath: /run/postgresql
            - name: tmp
              mountPath: /tmp
```

and under `volumes`:

```yaml
        - name: run
          emptyDir: {}
        - name: tmp
          emptyDir: {}
```

- `/run/postgresql`: socket and lock file (`/var/run` is a link to `/run`).
  An `emptyDir` is world-writable, so uid 70 can write there. The entrypoint's
  `chmod` on that directory fails as non-owner, but the script ignores that
  (`|| :`).
- `/tmp` didn't show up in the list, but only because the list comes from a
  normal start. On an **empty** data directory, the entrypoint runs `initdb` and
  the init script. Bash can put heredocs (`<<'EOSQL'`) into a temporary file
  under `/tmp`. A read-only `/tmp` would break exactly the rebuild case, which
  is rarely tested. The empty volume costs nothing.

### S4.2 WildFly

The image directories that WildFly writes to:

- `standalone/data`, `standalone/tmp`, `standalone/log` and `/tmp` contain
  nothing WildFly needs from the image (the Dockerfile deletes `data` and `log`;
  `standalone/tmp` and `/tmp` only hold leftovers of the build: `embedded-server/`,
  `postgresql.jar`, `configure.cli`): an empty `emptyDir` is enough.
- `standalone/configuration` and `standalone/deployments` contain files from
  the image (`standalone.xml`, the WAR) **and** get files written at runtime.
  An `emptyDir` over them would hide the image files. An init container from the
  **same image** copies them into `emptyDir`s first. Kustomize's `images` entry
  also sets the tag of init containers, so both always use the same build.

`k8s/20-app.yaml`, as the **first** init container (before `wait-postgres`):

```yaml
        - name: copy-wildfly-files
          image: itsm-demo
          imagePullPolicy: Never
          command:
            - sh
            - -c
            - cp -R /opt/jboss/wildfly/standalone/configuration/. /seed/configuration/ &&
              cp -R /opt/jboss/wildfly/standalone/deployments/. /seed/deployments/
          securityContext:
            allowPrivilegeEscalation: false
            capabilities: { drop: [ALL] }
            readOnlyRootFilesystem: true
          volumeMounts:
            - name: wildfly-configuration
              mountPath: /seed/configuration
            - name: wildfly-deployments
              mountPath: /seed/deployments
```

- `cp -R`, not `cp -a`: as uid 1000 the copy can't keep the owner `jboss:root`
  anyway. The copies belong to uid 1000, which is what WildFly runs as.
- `/.` copies the directory's contents including hidden files, not the
  directory itself.

Container `wildfly`: `readOnlyRootFilesystem: true` in its `securityContext`, and
the mounts:

```yaml
          volumeMounts:
            - name: wildfly-configuration
              mountPath: /opt/jboss/wildfly/standalone/configuration
            - name: credstore
              mountPath: /opt/jboss/wildfly/standalone/configuration/credstore
              readOnly: true
            - name: wildfly-deployments
              mountPath: /opt/jboss/wildfly/standalone/deployments
            - name: wildfly-data
              mountPath: /opt/jboss/wildfly/standalone/data
            - name: wildfly-tmp
              mountPath: /opt/jboss/wildfly/standalone/tmp
            - name: wildfly-log
              mountPath: /opt/jboss/wildfly/standalone/log
            - name: tmp
              mountPath: /tmp
```

The credstore Secret is mounted **inside** the configuration `emptyDir`. Nested
mounts work: the kubelet mounts the outer directory first.

`volumes`, next to `credstore`:

```yaml
        - name: wildfly-configuration
          emptyDir: {}
        - name: wildfly-deployments
          emptyDir: {}
        - name: wildfly-data
          emptyDir: {}
        - name: wildfly-tmp
          emptyDir: {}
        - name: wildfly-log
          emptyDir: {}
        - name: tmp
          emptyDir: {}
```

The init containers `wait-postgres` and `wait-keycloak` write nothing: they get
`readOnlyRootFilesystem: true` without any volume.

What `emptyDir` means for the data: it lives as long as the **pod**, not the
container. A container restart (for example after a failed liveness probe) keeps
it, a new pod starts empty. For WildFly that's how it was before: the image
filesystem was also fresh for every new pod. The log in `standalone/log` was
never persistent; `kubectl logs` shows the console output as before.

### S4.3 Check

```powershell
kubectl apply -k k8s
kubectl get pods -n itsm -w
```

A container that writes somewhere it isn't allowed to now fails with
`Read-only file system` (`kubectl logs`, or `kubectl logs -c <init container>`).

Then check:

1. **The setting is active**:

   ```powershell
   kubectl get pod -n itsm -l app=itsm-demo -o jsonpath='{range .items[0].spec.initContainers[*]}{.name}: {.securityContext.readOnlyRootFilesystem}{"\n"}{end}{range .items[0].spec.containers[*]}{.name}: {.securityContext.readOnlyRootFilesystem}{"\n"}{end}'
   kubectl exec -n itsm deploy/itsm-demo -c wildfly -- touch /opt/jboss/wildfly/standalone/x
   kubectl exec -n itsm deploy/postgres -- touch /var/lib/postgresql/x
   ```

   Expected: `true` four times, and `Read-only file system` for both `touch`.
   The test directories are writable for these users without S4 (`standalone/` belongs to `jboss`, `/var/lib/postgresql` is world-writable): a
   `Permission denied` would only mean "not your directory" and prove nothing.

2. **WildFly writes to its volumes**:

   ```powershell
   kubectl exec -n itsm deploy/itsm-demo -c wildfly -- ls /opt/jboss/wildfly/standalone/deployments /opt/jboss/wildfly/standalone/configuration/standalone_xml_history
   ```

   Expected: `itsm-demo.war` and `itsm-demo.war.deployed`, and the history files.

3. **Everything works**: log in, open and change a ticket, `/health/live` shows
   the version.

## Compose

Compose has most of the same settings, per service, under other names:

| Kubernetes | Compose |
|---|---|
| `runAsUser` / `runAsGroup` | `user: "70:70"` |
| `runAsNonRoot` | – (no check; `user:` is all there is) |
| `allowPrivilegeEscalation: false` | `security_opt: ["no-new-privileges:true"]` |
| `capabilities: drop: [ALL]` | `cap_drop: [ALL]` |
| `seccompProfile: RuntimeDefault` | – (Docker applies its default profile without any setting) |
| `readOnlyRootFilesystem: true` | `read_only: true` |
| `emptyDir` for scratch data | `tmpfs: [...]` (in memory, gone when the container stops) |
| `automountServiceAccountToken: false` | – (no API token in Compose) |

### postgres

```yaml
    user: "70:70"
    security_opt: ["no-new-privileges:true"]
    cap_drop: [ALL]
    read_only: true
    tmpfs: [/run/postgresql, /tmp]
```

The bind-mounted data directory `./data/postgres` already belongs to uid 70
(checked: Docker Desktop keeps Linux ownership on Windows bind mounts), so
Postgres can start as uid 70 directly. The root entrypoint used to `chown` it.

### keycloak and itsm-service

```yaml
    security_opt: ["no-new-privileges:true"]
    cap_drop: [ALL]
```

Both images already run as uid 1000. No `read_only`:

- **keycloak**: `start-dev` rewrites `/opt/keycloak/lib` at every start (S4).
- **itsm-service**: Compose has no init containers. The usual substitutes have
  catches: a named volume over `deployments/` is filled from the image only when
  it is **empty**, so after a rebuild WildFly would keep deploying the **old**
  WAR; a one-shot copy service (`depends_on: condition:
  service_completed_successfully`) works but adds a service and two volumes to
  the quick local setup. Compose is the development environment; the read-only
  filesystem is enforced where it matters, in the cluster.

### Check

```powershell
docker compose up -d --build
docker compose ps        # all running, postgres healthy
docker exec itsm-postgres sh -c 'id; grep -E "^(CapBnd|NoNewPrivs|Seccomp_filters):" /proc/1/status; touch /var/lib/postgresql/x'
```

Expected: uid 70, `CapBnd: 0000000000000000`, `NoNewPrivs: 1`, and `Read-only
file system`. Then log in at `http://localhost:8090/itsm-demo/`.
