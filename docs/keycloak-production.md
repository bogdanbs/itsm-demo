# Keycloak in production mode

Before: Keycloak runs `start-dev` from the upstream image. Development mode is meant
for a developer's machine. At every start it rebuilds itself (Quarkus
"augmentation": about 150 MB written into `/opt/keycloak/lib`, which takes time and
rules out a read-only root filesystem, see `security-context.md` S4). It also relaxes
production defaults (caching, hostname checks, HTTP).

After: a custom image `itsm-keycloak` where the build ran once at image build time.
The pod starts it with `start --optimized`: production mode, no rebuild, faster
start, and a read-only root filesystem.

## Build-time and runtime options

Keycloak sorts its options into two kinds (`kc.sh build --help` lists the
build-time ones):

| Kind | Examples here | When it takes effect |
|---|---|---|
| **build time** | `db=postgres`, `health-enabled=true` | baked into the image by `kc.sh build` |
| **runtime** | `cache`, `db-url-host`, `db-username`, `hostname`, `http-port`, `http-enabled`, `proxy-headers`, `import-realm` | at every start (args/env) |

Which kind an option is can change between Keycloak versions: `cache` used to be
a build-time option and is a runtime option in 26.3. `kc.sh build --help` in the
image you actually use is the reference. `kc.sh build` silently ignores runtime
options, and `show-config` only lists build-time options as `(Persisted)`.

`start-dev` and plain `start` run `kc.sh build` themselves before starting, which
is why they write into `lib/`. `start --optimized` skips that and uses what's in
the image. A build-time option passed at runtime with `--optimized` doesn't
change anything (Keycloak warns if the value differs from the image).

**Why `cache=local`**: production mode defaults to `cache=ispn`, a distributed
cache where Keycloak pods find each other via the database and talk to each other
on port 7800. With one replica there's nobody to talk to. During a rolling update,
the old and the new pod would try, and the NetworkPolicies block port 7800
between them. `local` keeps the caches inside the pod. User sessions are not lost
with it: Keycloak 26 stores them in the database (persistent user sessions). For
more than one replica, switch to `ispn` and allow 7800 between Keycloak pods in
both directions.

What `ispn` does here when it's left on (seen in the first deploy, when `cache`
was wrongly in the Dockerfile): the log shows `JGroups JDBC_PING discovery
enabled`, the new pod finds the old pod's address in the database, can't reach it
(NetworkPolicy), and after `too many JOIN attempts (10): becoming singleton` it
runs alone. It works, but each start waits for the join attempts. And if two pods
did reach each other, they would form a cluster you didn't plan for.

## K1. The image

`keycloak/Dockerfile` (a new top-level folder, not `docker/`: that folder is an
input of the app image tag, and a change here would retag the app):

```dockerfile
# Keycloak with the build step done at image build time: start with "start --optimized"
FROM quay.io/keycloak/keycloak:26.3.3 AS builder
ENV KC_DB=postgres \
    KC_HEALTH_ENABLED=true
RUN /opt/keycloak/bin/kc.sh build

FROM quay.io/keycloak/keycloak:26.3.3
COPY --from=builder /opt/keycloak/ /opt/keycloak/
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
```

- Multi-stage: the final image only gets the built `/opt/keycloak`, not the
  build stage's layers.
- The build options are stored in the image (`lib/quarkus/`); the `ENV` lines are
  only needed in the build stage.
- Same Keycloak version as before (26.3.3): the database was created by it, and a
  version change is a separate step (Keycloak migrates the schema on start).

Check the build locally if you like (Docker Desktop, not minikube):

```powershell
docker build -t itsm-keycloak:test keycloak
docker run --rm itsm-keycloak:test show-config | Select-String 'kc.db |kc.health-enabled'
```

## K2. deploy.ps1 builds and tags both images

Same tag rule as the app (`image-tags.md`): the last commit that changed the
image inputs, here the folder `keycloak/`. The Keycloak image rarely changes, so
the script builds it only when that tag isn't in minikube yet.

The current script replaces **every** `newTag:` line in `kustomization.yaml`. With
two images, the app's tag would overwrite Keycloak's. The replacement has to
target the `newTag` below the right `name`.

`scripts/deploy.ps1`, the part after the minikube check:

```powershell
function Get-ImageTag([string[]]$Inputs) {
  $tag = git log -1 --format=%h -- $Inputs
  if (git status --porcelain -- $Inputs) { $tag += '-dirty-' + (Get-Date -Format 'yyyyMMddHHmmss') }
  $tag
}

function Test-MinikubeImage([string]$Image) {
  [bool](minikube image ls | Select-String -SimpleMatch $Image)
}

function Set-KustomizeTag([string]$Name, [string]$Tag) {
  $file = 'k8s/kustomization.yaml'
  $text = Get-Content $file -Raw
  $pattern = "(?m)(^\s*- name: $([regex]::Escape($Name))\r?\n\s*newTag:)[^\r\n]*"
  if ($text -notmatch $pattern) { throw "no newTag for image $Name in $file" }
  Set-Content $file ($text -replace $pattern, "`$1 $Tag") -NoNewline
}

# App image
$appTag = Get-ImageTag 'src', 'pom.xml', 'Dockerfile', 'docker'
mvn -q clean package                              # target/itsm-demo.war + target/dependency/postgresql.jar
if ($LASTEXITCODE) { throw 'maven failed' }
minikube image build -t "itsm-demo:$appTag" --build-opt="opt=build-arg:IMAGE_TAG=$appTag" .
# minikube returns exit code 0 even when the build fails: check that the image exists
if (-not (Test-MinikubeImage "itsm-demo:$appTag")) { throw "image build failed: itsm-demo:$appTag not found" }

# Keycloak image: only built when this tag isn't in minikube yet
$kcTag = Get-ImageTag 'keycloak'
if (-not (Test-MinikubeImage "itsm-keycloak:$kcTag")) {
  minikube image build -t "itsm-keycloak:$kcTag" keycloak
  if (-not (Test-MinikubeImage "itsm-keycloak:$kcTag")) { throw "image build failed: itsm-keycloak:$kcTag not found" }
}

Set-KustomizeTag 'itsm-demo' $appTag
Set-KustomizeTag 'itsm-keycloak' $kcTag
kubectl apply -k k8s
kubectl annotate deploy/itsm-demo -n itsm kubernetes.io/change-cause="deploy itsm-demo:$appTag" --overwrite
kubectl annotate deploy/keycloak -n itsm kubernetes.io/change-cause="deploy itsm-keycloak:$kcTag" --overwrite
kubectl rollout status deploy/keycloak -n itsm
kubectl rollout status deploy/itsm-demo -n itsm
```

- `[^\r\n]*` instead of `.*`: `.` also matches `\r`, so on a file with CRLF line
  endings `.*` would eat the `\r` and leave a mixed line ending.
- The `-notmatch` check fails loudly if the `images` entry is missing or written
  differently, instead of silently changing nothing.
- `-NoNewline`: `Get-Content -Raw` already includes the final line break.
- `git log -- keycloak` only matches the top-level folder `keycloak/`, not
  `k8s/keycloak/` (pathspecs are relative to the repository root).
- The Keycloak tag needs a commit that contains `keycloak/`. Before that commit,
  `git log` returns nothing and the tag would be just `-dirty-<timestamp>`, which
  isn't even a valid image tag (tags can't start with `-`). So **commit K1
  first**, after the local `docker build` check.

## K3. Kustomize and the Deployment

`k8s/kustomization.yaml`, second entry under `images`:

```yaml
images:
  - name: itsm-demo
    newTag: <app tag>
  - name: itsm-keycloak
    newTag: <keycloak tag>
```

`k8s/30-keycloak.yaml`:

```yaml
          image: itsm-keycloak
          imagePullPolicy: Never   # built locally with "minikube image build"
          args:
            - start
            - --optimized
            - --http-enabled=true
            - --http-port=8080
            - --http-management-port=9000
            - --hostname=http://keycloak.itsm.test
            - --proxy-headers=xforwarded
            - --cache=local
            - --import-realm
```

and remove the `KC_DB` env entry: `db` is a build-time option and is in the image
now. The other `KC_DB_*` entries stay (connection details are runtime options).

- `--health-enabled=true` is gone from the args: build time, in the image.
- `--cache=local`: runtime option, see "Why `cache=local`" above.
- `--http-enabled=true`: production mode only serves HTTPS unless told
  otherwise. TLS isn't set up anywhere in this setup yet (the ingress speaks plain
  HTTP too). That would be its own topic, at the ingress.
- `--import-realm` works in production mode as before: it imports realms that
  don't exist yet and skips existing ones.
- The realm keeps the default `sslRequired: external`: requests from private
  addresses (`127.0.0.1`, `10.x`, `192.168.x`) may use HTTP. The browser comes
  through the tunnel and the ingress; with `proxy-headers=xforwarded` Keycloak
  takes the client address from `X-Forwarded-For`.

## K4. Check

```powershell
.\scripts\deploy.ps1
kubectl logs -n itsm deploy/keycloak | Select-String 'started in|Profile|augment|build|JGroups|JOIN'
```

Expected: `Keycloak 26.3.3 on JVM (powered by Quarkus 3.x) started in ...s`, the
`prod` profile, and nothing about a build or augmentation. Of JGroups only the
line `JGroups JDBC_PING discovery enabled` remains (logged regardless of the
cache setting); with `cache=local` there's no `Starting JGroups channel`, no JOIN
attempts, and the pod listens on no JGroups port (7800, 57800). Two warnings are expected without
TLS: `hostname is configured to use HTTP` at the start and `Non-secure context
detected; cookies are not secured` on requests. Then:

- log in at `http://itsm.itsm.test/itsm-demo/` (OIDC via Keycloak),
- the admin console at `http://keycloak.itsm.test/admin/` (production mode warns
  in the log about the bootstrap admin; that's expected until a permanent admin
  exists),
- compare the start time with the old `start-dev` log line if you noted it.

## K5. Read-only root filesystem

First list what the new Keycloak writes (after a start and a login; the method
from `security-context.md` S4). The commands run on the minikube node, not in the
pod: the container doesn't see its own overlay layers and has neither `sudo` nor
`crictl`. Open a shell on the node with `minikube ssh`, then:

```sh
id=$(sudo crictl ps --name '^keycloak$' -q | head -1)
up=$(awk -v id="$id" '$2 ~ id && $3=="overlay" {print $4}' /proc/mounts | tr , '\n' | grep '^upperdir=' | cut -d= -f2)
sudo find "$up" -maxdepth 5
```

`/opt/keycloak/lib` should no longer appear. What remains is expected under
`/opt/keycloak/data` (transaction logs, temporary files) and `/tmp`. Mount
`emptyDir`s there and switch the filesystem to read-only:

```yaml
          securityContext:
            allowPrivilegeEscalation: false
            capabilities: { drop: [ALL] }
            readOnlyRootFilesystem: true
          volumeMounts:
            - name: data
              mountPath: /opt/keycloak/data
            - name: realm
              mountPath: /opt/keycloak/data/import
              readOnly: true
            - name: tmp
              mountPath: /tmp
```

```yaml
      volumes:
        - name: data
          emptyDir: {}
        - name: tmp
          emptyDir: {}
        - name: realm
          ...
```

- The realm import stays mounted **inside** the `data` emptyDir (nested mount, as
  with WildFly's credstore).
- `/opt/keycloak/data` holds nothing from the image that's needed at runtime;
  the transaction log lasts as long as the pod, as before.

If the list shows anything else, that needs a volume too. Check as in
`security-context.md` S4.3:

```powershell
kubectl exec -n itsm deploy/keycloak -- touch /opt/keycloak/x
```

Expected: `Read-only file system` (`/opt/keycloak` belongs to the `keycloak` user,
so without S4 this would succeed).

## Compose

Compose keeps the upstream image with `start-dev` and its built-in dev database
(see `keycloak-realm-and-compose-login.md`): the image built here has
`db=postgres` baked in, and the local setup doesn't need production mode.
