$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot)          # project root

# minikube commands fail silently when the cluster is down: check up front
minikube status
if ($LASTEXITCODE) { throw "minikube is not running (status exit code $LASTEXITCODE): run 'minikube start' first" }

function Get-ImageTag([string[]]$Inputs) {
    $tag = git log -1 --format=%h -- $Inputs
    if (-not $tag) { throw "no commit touches $($Inputs -join ', ') yet: commit it first" }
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