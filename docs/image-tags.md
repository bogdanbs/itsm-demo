# Image tags that follow the code

Before: every build is `itsm-demo:0.1.0`. The Deployment never changes, so
`kubectl apply` doesn't roll out a new build (`rollout restart` needed), the running
code can't be identified, and there's no previous image to go back to.

After: the tag says which code is in the image. A new tag changes the pod template,
so `kubectl apply -k k8s` rolls out by itself (like the realm ConfigMap hash), and
`kubectl rollout undo` goes back to the previous image.

## The tag

- **Last commit that touched the image inputs**: `src/`, `pom.xml`, `Dockerfile`,
  `docker/`. Changes elsewhere (docs, `k8s/`) don't produce a new tag, so no
  needless rebuild/rollout.
- **Uncommitted changes in those paths**: `-dirty-<timestamp>` appended. Every dirty
  build gets its own tag (otherwise two different builds would share one tag, the
  same problem as before).

```powershell
$inputs = 'src', 'pom.xml', 'Dockerfile', 'docker'
$tag = git log -1 --format=%h -- $inputs
if (git status --porcelain -- $inputs) { $tag += '-dirty-' + (Get-Date -Format 'yyyyMMddHHmmss') }
```

## G1. Kustomize sets the tag

`k8s/20-app.yaml`: image without a meaningful tag

```yaml
          image: itsm-demo
          imagePullPolicy: Never
```

`k8s/kustomization.yaml`:

```yaml
images:
  - name: itsm-demo
    newTag: <tag>
```

Kustomize replaces the tag of every container using `itsm-demo`. Check:
`kubectl kustomize k8s | Select-String 'image: itsm-demo'`.

## G2. Build and deploy script (`scripts/deploy.ps1`)

```powershell
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot)          # project root

$inputs = 'src', 'pom.xml', 'Dockerfile', 'docker'
$tag = git log -1 --format=%h -- $inputs
if (git status --porcelain -- $inputs) { $tag += '-dirty-' + (Get-Date -Format 'yyyyMMddHHmmss') }

mvn -q clean package                              # target/itsm-demo.war + target/dependency/postgresql.jar
if ($LASTEXITCODE) { throw 'maven failed' }
minikube image build -t "itsm-demo:$tag" --build-opt="opt=build-arg:IMAGE_TAG=$tag" .
# minikube returns exit code 0 even when the build fails: check that the image exists
if (-not (minikube image ls | Select-String -SimpleMatch "itsm-demo:$tag")) { throw "image build failed: itsm-demo:$tag not found" }

(Get-Content k8s/kustomization.yaml) -replace '^(\s*newTag:).*', "`$1 $tag" |
  Set-Content k8s/kustomization.yaml
kubectl apply -k k8s
kubectl annotate deploy/itsm-demo -n itsm kubernetes.io/change-cause="deploy itsm-demo:$tag" --overwrite
kubectl rollout status deploy/itsm-demo -n itsm
```

- The `change-cause` annotation is copied to the current revision: `kubectl rollout
  history` shows `deploy itsm-demo:<tag>` instead of `<none>`.
- `-replace` on the `newTag:` line works while it's the only one in the file
  (`kustomize edit set image` would be the proper tool, but needs the standalone
  `kustomize` binary).
- External programs don't stop the script on failure even with
  `$ErrorActionPreference = 'Stop'`: hence the `$LASTEXITCODE` check after Maven.
- **`minikube image build` returns 0 even when the build fails.** Without the
  `image ls` check, the script writes the tag of a non-existent image into
  `kustomization.yaml`; the new pod hangs in `ErrImageNeverPull` (the old pod keeps
  running: the rolling update waits for the new one to become ready).
- `--build-opt`: see G4 (without G4, leave it out).
- The changed `newTag` in `kustomization.yaml` is the record of what runs in the
  cluster: commit it with the next commit ("deploy <tag>").

## G3. Check

```powershell
kubectl get deploy itsm-demo -n itsm -o jsonpath='{.spec.template.spec.containers[0].image}'
kubectl rollout history deploy/itsm-demo -n itsm
```

Rollback to the previous image: `kubectl rollout undo deploy/itsm-demo -n itsm`
(the next `apply -k` sets the tag from `kustomization.yaml` again).

## G4. The tag inside the image, shown by the health endpoint

The running version is then visible without `kubectl`:
`curl.exe http://itsm.itsm.test/itsm-demo/api/health/live` →
`{"status":"UP","version":"<tag>"}`.

`Dockerfile`, at the **end** (a changing build argument invalidates the build cache
from where it's used; at the end, WildFly setup and WAR layers stay cached):

```dockerfile
# 3) Image tag, from the build (scripts/deploy.ps1); "dev" when built without it
ARG IMAGE_TAG=dev
ENV ITSM_IMAGE_TAG=$IMAGE_TAG
LABEL org.opencontainers.image.version=$IMAGE_TAG
```

`ARG` exists only during the build; `ENV` copies it into the image as an environment
variable of the container. The `LABEL` (standard OCI name) shows the tag in the
image metadata.

`scripts/deploy.ps1` (as in G2):

```powershell
minikube image build -t "itsm-demo:$tag" --build-opt="opt=build-arg:IMAGE_TAG=$tag" .
```

The syntax depends on minikube's container runtime (`minikube profile list`):

- **containerd** (this setup): minikube builds with BuildKit's `buildctl`; build
  arguments are `--opt build-arg:NAME=value`, hence `opt=build-arg:...`.
  `build-arg=...` fails with `flag provided but not defined: -build-arg`, while
  `minikube image build` still returns exit code 0.
- docker runtime: `--build-opt="build-arg=IMAGE_TAG=$tag"`.

Check the image: `minikube ssh -- "sudo crictl inspecti itsm-demo:<tag>" | Select-String ITSM_IMAGE_TAG`.

`HealthResource.java`:

```java
private static final String IMAGE_TAG =
        System.getenv().getOrDefault("ITSM_IMAGE_TAG", "unknown");

public Response live() {
    return Response.ok().entity(Map.of("status", "UP", "version", IMAGE_TAG)).build();
}
```

Compose builds without the argument: `"version":"dev"`.

Why this way: the Downward API can't expose a container's image to the container;
Maven resource filtering would make the WAR differ per tag, although the tag
describes the image.

Rollback test: deploy → version shown; `rollout undo` → previous version (or no
`version` field for images built before G4); `apply -k` → back.

## Clean up old images

Every build stays in minikube's image store:

```powershell
minikube image ls | Select-String itsm-demo
minikube image rm itsm-demo:<old-tag>
```

Keep the running and the previous one (for `rollout undo`).

## Compose

Compose builds with `docker compose up -d --build` and recreates the container when
the image changed; the tag doesn't matter there.
