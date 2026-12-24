# Renews the Istio mesh certificates after the PC slept.
#
# Workload certificates are valid for 24 h and are renewed after about 12 h by
# a timer that doesn't run while the machine sleeps. After a night of sleep they
# can expire unnoticed: new mesh connections then fail with "certificate expired"
# (ztunnel log) or "upstream connect error ... connection termination" (browser).
# Restarting ztunnel and the Istio-managed gateways (ingress gateway, later
# waypoints) makes them request new certificates from istiod on startup.
#
# Open connections drop during the restart; the apps' DB pools reconnect.

$ErrorActionPreference = 'Stop'

function Invoke-Checked([scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE) { throw "failed (exit code $LASTEXITCODE): $Command" }
}

minikube status | Out-Null
if ($LASTEXITCODE) { throw "minikube is not running (status exit code $LASTEXITCODE): run 'minikube start' first" }

# Every Deployment Istio created for a Gateway resource, in any namespace
$managed = 'gateway.istio.io/managed=istio.io-gateway-controller'
$gateways = kubectl get deploy -A -l $managed -o jsonpath='{range .items[*]}{.metadata.namespace}/{.metadata.name}{"\n"}{end}'
if ($LASTEXITCODE) { throw 'could not list the Istio gateway deployments' }
$gateways = @($gateways | Where-Object { $_ })

Write-Host '== ztunnel'
Invoke-Checked { kubectl rollout restart ds/ztunnel -n istio-system }
Invoke-Checked { kubectl rollout status ds/ztunnel -n istio-system --timeout=120s }

foreach ($gw in $gateways) {
    $ns, $name = $gw -split '/'
    Write-Host "== gateway $ns/$name"
    Invoke-Checked { kubectl rollout restart deploy/$name -n $ns }
    Invoke-Checked { kubectl rollout status deploy/$name -n $ns --timeout=120s }
}

# Show the result: VALID CERT must be true, NOT BEFORE just now
Write-Host "`n== ztunnel workload certificates"
istioctl ztunnel-config certificates | Select-String -Pattern 'CERTIFICATE NAME|Leaf'
foreach ($gw in $gateways) {
    $ns, $name = $gw -split '/'
    Write-Host "`n== $ns/$name certificates"
    istioctl proxy-config secret -n $ns deploy/$name
}
