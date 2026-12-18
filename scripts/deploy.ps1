$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot)          # project root

# minikube commands fail silently when the cluster is down: check up front
minikube status
if ($LASTEXITCODE) { throw "minikube is not running (status exit code $LASTEXITCODE): run 'minikube start' first" }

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