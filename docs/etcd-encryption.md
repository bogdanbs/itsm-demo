# etcd encryption at rest (minikube)

Kubernetes stores Secrets in etcd. By default they are stored **unencrypted**
(protobuf, the values readable as-is; base64 is only the API representation).
Anyone with the etcd data directory, an etcd backup or direct etcd access reads
every Secret, bypassing RBAC.

With an `EncryptionConfiguration`, the API server encrypts Secrets before writing
them to etcd and decrypts them when reading. `kubectl get secret` behaves exactly
as before.

| Layer             | Protected by                      |
|-------------------|-----------------------------------|
| git / GitHub      | SOPS + age (`encrypted-secrets.md`) |
| API access        | RBAC (`security-setup.md`, C)     |
| etcd on disk      | this                              |

Setup: minikube, docker driver, containerd, Kubernetes 1.35. Placeholders:
`<encryption-key>` = 32 random bytes, base64.

## F1. Look at etcd before

etcd runs as the static pod `etcd-minikube`; its image contains `etcdctl`. Read the
raw value of `itsm-db` and check whether the key names are in it (prints no values):

```powershell
$c = '/var/lib/minikube/certs/etcd'
$t = (kubectl -n kube-system exec etcd-minikube -- etcdctl --endpoints=https://127.0.0.1:2379 `
  --cacert=$c/ca.crt --cert=$c/server.crt --key=$c/server.key `
  get /registry/secrets/itsm/itsm-db --print-value-only) -join "`n"
"prefix: " + ($t.Substring(0,30) -replace '[^\x20-\x7e]','.')
"DB_PASSWORD readable: " + $t.Contains('DB_PASSWORD')
```

Before: prefix `k8s....v1..Secret...`, `DB_PASSWORD readable: True` (the values
are there too, in clear text).

## F2. Key and configuration file

The API server pod mounts `/var/lib/minikube/certs` from the node, so the file goes
there. minikube copies everything under `%USERPROFILE%\.minikube\files\` into the
node at every start (same relative path), so the file survives restarts:

```powershell
$dir = "$env:USERPROFILE\.minikube\files\var\lib\minikube\certs\encryption"
New-Item -ItemType Directory -Force $dir | Out-Null
$key = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
@"
apiVersion: apiserver.config.k8s.io/v1
kind: EncryptionConfiguration
resources:
  - resources:
      - secrets
    providers:
      - secretbox:
          keys:
            - name: key1
              secret: $key
      - identity: {}
"@ | Set-Content "$dir\encryption-config.yaml"
Remove-Variable key
```

- **Order of providers matters.** The first one encrypts all writes; all of them
  are tried for reads. `identity: {}` (= no encryption) stays last so the existing,
  still unencrypted Secrets remain readable until F4 rewrites them.
- `secretbox` (XSalsa20-Poly1305) is the recommended local provider; `aescbc` is
  discouraged, `aesgcm` needs rotation every 200k writes. Production uses `kms` v2
  (key in an external KMS, see "Limits").
- The file contains the key in clear text: keep it out of the repository (F5 backs
  it up with SOPS).

## F3. Restart the API server with the configuration

```powershell
minikube stop
minikube start --extra-config=apiserver.encryption-provider-config=/var/lib/minikube/certs/encryption/encryption-config.yaml
```

- Works on an existing cluster (tested with minikube 1.38): minikube regenerates the
  API server manifest on start.
- `--extra-config` is stored in the minikube profile: later plain `minikube start`
  keep it. The other start options are stored too and don't need repeating.
- Restart `minikube tunnel` afterwards.

Check the flag is active:

```powershell
(kubectl -n kube-system get pod -l component=kube-apiserver -o json | ConvertFrom-Json).items[0].spec.containers[0].command | Select-String encryption
```

**If the API server doesn't come up** (typo in the file, wrong key length:
`kubectl` gets "connection refused"): fix the file under `.minikube\files\...`
and `minikube start` again. Logs: `minikube logs | Select-String encryption`.

## F4. Encrypt the existing Secrets

Only writes are encrypted; existing Secrets stay as they are until written again.
Rewrite all of them unchanged:

```powershell
kubectl get secrets -A -o json | kubectl replace -f -
```

Repeat F1. Now: prefix `k8s:enc:secretbox:v1:key1:`, `DB_PASSWORD readable: False`.
`kubectl get secret itsm-db -n itsm` and the app work as before.

## F5. Back up the key

Without the key, the API server can't read any Secret any more. Back up the config
file encrypted in git with SOPS. Add a rule to `.sops.yaml` (before the others is
fine; only the key value gets encrypted):

```yaml
  - path_regex: ^secrets[/\\]minikube[/\\].*\.yaml$
    encrypted_regex: ^secret$
    age: age1...your-public-key...
```

```powershell
sops encrypt --filename-override secrets/minikube/encryption-config.yaml `
  --output secrets/minikube/encryption-config.yaml `
  "$env:USERPROFILE\.minikube\files\var\lib\minikube\certs\encryption\encryption-config.yaml"
```

Restore: `sops decrypt --output <that path> secrets/minikube/encryption-config.yaml`.

(Even if the key were lost: all Secrets are in `secrets/k8s/` as SOPS files and
could be applied to a new cluster.)

## Key rotation

1. Add `key2` **as second** key under `secretbox`, restart (all API servers must be
   able to read key2 before any writes with it).
2. Move `key2` to the first position, restart.
3. `kubectl get secrets -A -o json | kubectl replace -f -` (everything now key2).
4. Remove `key1`, restart.

## Disabling

Put `identity: {}` first (keep `secretbox` second for reading), restart, replace all
Secrets, then remove the `--extra-config` (`minikube start --extra-config=apiserver.encryption-provider-config=`)
and restart.

## Limits

- The key is on the same machine as etcd (in minikube even the same container). It
  protects etcd backups, snapshots and copied data directories, not a root user on
  the node.
- Through the API everything is decrypted as before: access is still controlled by
  RBAC (C).
- Production: `kms` v2 provider, the key encryption key stays in an external KMS
  (cloud KMS, HashiCorp Vault via a KMS plugin); the API server only holds
  short-lived data keys.
