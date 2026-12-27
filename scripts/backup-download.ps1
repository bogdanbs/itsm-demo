# Copies the newest Postgres backup set off the cluster, encrypted with age.
#
# The CronJob (k8s/15-postgres-backup.yaml) keeps dumps only in the PVC
# postgres-backup on the minikube node. This script copies the newest set (all
# dumps with the latest timestamp: itsm and keycloak) into a folder outside the
# repo, encrypts each with your age key (the one SOPS uses) and checks that the
# encrypted file decrypts to the same bytes. Plaintext copies are deleted.
#
# Usage: scripts/backup-download.ps1 -Destination <backup-folder>
# A set already in the folder (*.dump.age) is skipped.
# See docs/postgres-backup.md B4.

param(
    [Parameter(Mandatory)] [string]$Destination,
    [string]$KeyFile = (Join-Path $env:APPDATA 'sops\age\keys.txt')
)

$ErrorActionPreference = 'Stop'

function Invoke-Checked([scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE) { throw "failed (exit code $LASTEXITCODE): $Command" }
}

# --- Preconditions --------------------------------------------------------

minikube status | Out-Null
if ($LASTEXITCODE) { throw "minikube is not running (status exit code $LASTEXITCODE): run 'minikube start' first" }
if (-not (Get-Command age -ErrorAction SilentlyContinue)) { throw 'age not found in PATH' }
if (-not (Test-Path $KeyFile -PathType Leaf)) { throw "age key file not found: $KeyFile" }
if (-not (Test-Path $Destination -PathType Container)) { throw "destination folder not found: $Destination" }

# The dumps hold password hashes, OTP secrets and the client secret: never
# inside the repo, not even encrypted.
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path.TrimEnd('\')
$dest = (Resolve-Path $Destination).Path.TrimEnd('\')
if (($dest + '\').StartsWith($repo + '\', [StringComparison]::OrdinalIgnoreCase)) {
    throw "destination is inside the repo ($repo): choose a folder outside it"
}

# --- Helper pod -----------------------------------------------------------
# Mounts the backup PVC read-only. No network access needed, no credentials.
# Meets the Pod Security Standard "restricted" that itsm enforces.

$ns = 'itsm'
$pod = 'postgres-backup-download'
$manifest = @"
apiVersion: v1
kind: Pod
metadata:
  name: $pod
  namespace: $ns
spec:
  automountServiceAccountToken: false
  restartPolicy: Never
  terminationGracePeriodSeconds: 0   # sleep ignores SIGTERM: don't wait 30 s
  securityContext:
    runAsNonRoot: true
    runAsUser: 70
    runAsGroup: 70
    seccompProfile: { type: RuntimeDefault }
  containers:
    - name: shell
      image: postgres:16-alpine
      command: ["sleep", "600"]
      securityContext:
        allowPrivilegeEscalation: false
        capabilities: { drop: [ ALL ] }
        readOnlyRootFilesystem: true
      volumeMounts:
        - { name: backup, mountPath: /backup, readOnly: true }
  volumes:
    - name: backup
      persistentVolumeClaim: { claimName: postgres-backup, readOnly: true }
"@

$pushed = $false
try {
    Write-Host "== helper pod $ns/$pod"
    # A leftover from an earlier run may still be terminating: wait until gone
    Invoke-Checked { kubectl delete pod $pod -n $ns --ignore-not-found --wait=true }
    Invoke-Checked { $manifest | kubectl apply -f - }
    Invoke-Checked { kubectl wait --for=condition=ready pod/$pod -n $ns --timeout=120s }

    # --- Newest set: all dumps with the latest timestamp ------------------
    $names = kubectl exec -n $ns $pod -- sh -c 'cd /backup && ls -1 *.dump 2>/dev/null'
    $dumps = @($names | ForEach-Object {
        if ($_ -match '^(?<db>.+)-(?<ts>\d{8}-\d{6})\.dump$') {
            [pscustomobject]@{ Name = $_; Db = $Matches.db; Ts = $Matches.ts }
        }
    })
    if (-not $dumps) { throw 'no dumps found in the backup PVC: run the CronJob first (docs/postgres-backup.md B3)' }
    $latest = $dumps | Group-Object Ts | Sort-Object Name -Descending | Select-Object -First 1
    Write-Host "== newest set: $($latest.Name) ($(@($latest.Group.Db) -join ', '))"

    Push-Location $dest
    $pushed = $true

    foreach ($f in $latest.Group) {
        $plain = $f.Name
        $target = "$plain.age"
        $check = "$plain.check"
        if (Test-Path $target) {
            Write-Host "   $target already there, skipped"
            continue
        }
        try {
            # Relative local path: kubectl cp reads "C:\..." as <pod>:<path>
            # (its "tar: removing leading '/'" notice is harmless, hence *> $null)
            Invoke-Checked { kubectl cp "${ns}/${pod}:/backup/$plain" $plain *> $null }
            $remoteSize = [long](kubectl exec -n $ns $pod -- stat -c %s "/backup/$plain")
            $localSize = (Get-Item $plain).Length
            if ($localSize -ne $remoteSize) { throw "$plain`: copied $localSize bytes, expected $remoteSize" }

            Invoke-Checked { age -e -i $KeyFile -o $target $plain }

            # Round trip: the encrypted file must decrypt to the same bytes
            Invoke-Checked { age -d -i $KeyFile -o $check $target }
            if ((Get-FileHash $plain).Hash -ne (Get-FileHash $check).Hash) { throw "$target does not decrypt to the original" }

            Write-Host "   $target ($localSize bytes plaintext, decrypt checked)"
        }
        catch {
            Remove-Item $target -ErrorAction SilentlyContinue
            throw
        }
        finally {
            Remove-Item $plain, $check -ErrorAction SilentlyContinue
        }
    }
}
finally {
    if ($pushed) { Pop-Location }
    kubectl delete pod $pod -n $ns --ignore-not-found --wait=false | Out-Null
}

Write-Host "`n== $dest"
Get-ChildItem $dest -Filter '*.dump.age' | Sort-Object Name -Descending | Select-Object -First 6 Name, Length, LastWriteTime | Format-Table -AutoSize
