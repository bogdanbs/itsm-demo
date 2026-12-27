# Postgres backup and restore

Before: everything that matters lives in one PVC, `postgres-data`, on the
minikube node:

- database `itsm`: the tickets (schema `itsm`, Flyway history);
- database `keycloak`: both realms, the users, the permanent admin with its OTP,
  the `master` frontend URL.

There's no copy. A deleted PVC, a broken minikube, or a bad migration and it's
gone. It happened once already: the first Keycloak admin disappeared with a
database.

After:

- a **CronJob** dumps both databases every 6 hours into a second PVC,
  `postgres-backup`, and keeps the last 14 dumps per database;
- it logs in as a **read-only role** `<backup-user>` (`pg_read_all_data`), not as
  the superuser: a leaked backup password can read, but not change or delete;
- dumps are **copied off the cluster**, encrypted with your age key;
- a **restore** has been done, not just planned: first into a test database,
  then for real into an empty Postgres.

A backup is only as good as the last restore that worked. B5 and B6 are the
point of this walkthrough, not an add-on.

```
 itsm namespace
 ┌───────────────┐  pg_dump  ┌──────────────────┐  writes  ┌─────────────────┐
 │ CronJob       │──────────►│ postgres         │          │ PVC             │
 │ postgres-     │  (HBONE,  │ itsm, keycloak   │          │ postgres-backup │
 │ backup        │  15008)   └──────────────────┘          └────────┬────────┘
 └───────┬───────┘                                                  │ kubectl cp
         └──────────────────────────────────────────────────────────┤
                                                                    ▼
                                                 your PC: *.dump.age (age-encrypted)
```

New file `k8s/15-postgres-backup.yaml`, added to the `resources` in
`kustomization.yaml`. Plus changes in `10-postgres.yaml`,
`60-network-policies.yaml`, `65-mesh.yaml`, a new init script and a new
Secret.

## B0. Current state

```powershell
kubectl exec -n itsm deploy/postgres -- sh -c `
  'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "select datname, pg_size_pretty(pg_database_size(datname)) from pg_database where not datistemplate"'
```

Expected: `postgres`, `itsm` and `keycloak`, a few MB each. Compressed dumps
will be much smaller.

- `pg_dump` takes a consistent snapshot of **one** database while it's in use.
  The app and Keycloak keep running.
- Roles (users and passwords) are not part of a database dump: they're global.
  Here that's fine: the init scripts create them from the Secrets on an empty
  data directory (see B6).

## B1. A read-only backup role

**The Secret**, as in `encrypted-secrets.md` E3:

```powershell
kubectl create secret generic postgres-backup -n itsm --from-literal=username=<backup-user> --from-literal=password="<backup-password>" --dry-run=client -o yaml > secrets-local/postgres-backup.yaml
sops encrypt --filename-override secrets/k8s/postgres-backup.sops.yaml --output secrets/k8s/postgres-backup.sops.yaml secrets-local/postgres-backup.yaml
sops decrypt secrets/k8s/postgres-backup.sops.yaml | kubectl apply -f -
```

**The role**, in a new init script `k8s/postgres/init-backup-role.sh`:

```sh
# Runs once on an empty data directory (postgres image entrypoint), and can be
# run by hand in the running pod. Creates the read-only role for backups.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v bk_user="$BACKUP_DB_USERNAME" -v bk_pass="$BACKUP_DB_PASSWORD" <<'EOSQL'
CREATE ROLE :"bk_user" LOGIN PASSWORD :'bk_pass' IN ROLE pg_read_all_data;
EOSQL
```

- `pg_read_all_data` (since Postgres 14): `SELECT` on every table and sequence,
  `USAGE` on every schema, in all databases, now and in the future. Exactly
  what `pg_dump` needs, nothing to write.
- A separate file next to the existing `k8s/postgres/init-keycloak-db.sh`
  (Keycloak's role and database; it stays unchanged). The existing database
  needs the backup role too, so this file is run by hand once (below).
  Appended to `init-keycloak-db.sh`, that run would also try to create
  Keycloak's role and database again, and fail.

In `kustomization.yaml`, add the new file to the `postgres-init` ConfigMap. The
existing line stays: the ConfigMap holds exactly the files listed here, and
the image's entrypoint runs all of them (alphabetical order) on an empty data
directory:

```yaml
  - name: postgres-init
    namespace: itsm
    files:
      - init-keycloak-db.sh=postgres/init-keycloak-db.sh
      - init-backup-role.sh=postgres/init-backup-role.sh
```

In `k8s/10-postgres.yaml`, the Postgres container gets the two variables the
script uses (next to `KC_DB_USERNAME`/`KC_DB_PASSWORD`):

```yaml
            - name: BACKUP_DB_USERNAME
              valueFrom: { secretKeyRef: { name: postgres-backup, key: username } }
            - name: BACKUP_DB_PASSWORD
              valueFrom: { secretKeyRef: { name: postgres-backup, key: password } }
```

```powershell
kubectl apply -k k8s
kubectl rollout status deploy/postgres -n itsm
```

Postgres restarts (`Recreate`), the app and Keycloak reconnect by themselves.

**Create the role in the existing database** with the same script. The init
scripts only run on an empty data directory, so here it has to be run once by
hand:

```powershell
kubectl exec -n itsm deploy/postgres -- sh /docker-entrypoint-initdb.d/init-backup-role.sh
```

Expected: `CREATE ROLE`.

**Check that it can read but not write.** As the backup role, over the network
like the CronJob. `-h "$(hostname -i)"` connects through the pod's own IP, so
the password is really checked: the Postgres image trusts the socket and
`127.0.0.1`/`::1` without any password (`security-setup.md` D3), a test via
`localhost` would succeed with any password:

```powershell
kubectl exec -n itsm deploy/postgres -- sh -c `
  'export PGPASSWORD="$BACKUP_DB_PASSWORD"; psql -h "$(hostname -i)" -U "$BACKUP_DB_USERNAME" -d itsm -Atc "select count(*) from itsm.tickets"; psql -h "$(hostname -i)" -U "$BACKUP_DB_USERNAME" -d itsm -c "delete from itsm.tickets"'
```

Expected: the number of tickets, then `ERROR: permission denied for table
tickets`.

## B2. Storage and the CronJob

`k8s/15-postgres-backup.yaml`:

```yaml
apiVersion: v1
kind: ServiceAccount
metadata:
  name: postgres-backup
  namespace: itsm
automountServiceAccountToken: false
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: postgres-backup
  namespace: itsm
spec:
  accessModes: ["ReadWriteOnce"]
  resources:
    requests:
      storage: 1Gi
---
apiVersion: batch/v1
kind: CronJob
metadata:
  name: postgres-backup
  namespace: itsm
spec:
  schedule: "0 */6 * * *"           # every 6 hours (UTC)
  startingDeadlineSeconds: 21600    # missed while the PC slept: run once on wake-up
  concurrencyPolicy: Forbid
  successfulJobsHistoryLimit: 3
  failedJobsHistoryLimit: 3
  jobTemplate:
    spec:
      backoffLimit: 1
      activeDeadlineSeconds: 600
      template:
        metadata:
          labels: { app: postgres-backup }
        spec:
          serviceAccountName: postgres-backup
          automountServiceAccountToken: false
          restartPolicy: Never
          securityContext:
            runAsNonRoot: true
            runAsUser: 70
            runAsGroup: 70
            fsGroup: 70
            seccompProfile: { type: RuntimeDefault }
          containers:
            - name: pg-dump
              image: postgres:16-alpine
              command: ["sh", "-c"]
              args:
                - |
                  set -eu
                  ts=$(date -u +%Y%m%d-%H%M%S)
                  for db in "$ITSM_DB" keycloak; do
                    pg_dump -h postgres -d "$db" -Fc -f "/backup/$db-$ts.dump.tmp"
                    mv "/backup/$db-$ts.dump.tmp" "/backup/$db-$ts.dump"
                    echo "dumped $db: $(du -h "/backup/$db-$ts.dump" | cut -f1)"
                    ls -1t /backup/"$db"-*.dump | tail -n +15 | xargs -r rm --
                  done
                  ls -l /backup
              env:
                - name: PGUSER
                  valueFrom: { secretKeyRef: { name: postgres-backup, key: username } }
                - name: PGPASSWORD
                  valueFrom: { secretKeyRef: { name: postgres-backup, key: password } }
                - name: ITSM_DB
                  valueFrom: { secretKeyRef: { name: itsm-db, key: DB_NAME } }
              securityContext:
                allowPrivilegeEscalation: false
                capabilities: { drop: [ ALL ] }
                readOnlyRootFilesystem: true
              volumeMounts:
                - { name: backup, mountPath: /backup }
          volumes:
            - name: backup
              persistentVolumeClaim: { claimName: postgres-backup }
```

- **`postgres:16-alpine`**, the same image as the server: `pg_dump` must not be
  older than the server.
- **`-Fc`** (custom format): compressed, and `pg_restore` can restore single
  tables from it or skip owners.
- **`.tmp`, then `mv`**: a dump that broke off halfway never looks like a
  finished one.
- **Keep the last 14 per database**, by count, not by age. "Delete everything
  older than 7 days" would wipe all backups after the cluster was off for a
  week.
- **`PGUSER`/`PGPASSWORD`**: `pg_dump` reads them from the environment; the
  password doesn't appear in the args.
- **The schedule** counts only while minikube runs. `startingDeadlineSeconds`
  lets a run that was missed (PC asleep) start late, once, if it's less than 6
  hours late.
- **Same node, same disk**: this PVC protects against a deleted database or
  PVC, a bad migration, a mistake. Not against losing minikube itself: that's
  what B4 is for. Note: minikube's storage class deletes the data when the PVC
  is deleted (`RECLAIMPOLICY Delete`).

**NetworkPolicies** in `k8s/60-network-policies.yaml`:

- `postgres-from-app-and-keycloak`: a third `from` entry,
  `- podSelector: { matchLabels: { app: postgres-backup } }`;
- `dns-egress`: `postgres-backup` in the `values` list;
- a new policy for the backup's own egress:

```yaml
---
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: postgres-backup-egress
  namespace: itsm
spec:
  podSelector:
    matchLabels: { app: postgres-backup }
  policyTypes: [Egress]
  egress:
    - to:
        - podSelector: { matchLabels: { app: postgres } }
      ports:
        - { protocol: TCP, port: 15008 }
```

**AuthorizationPolicy** in `k8s/65-mesh.yaml`, policy `postgres`: a third
principal, `cluster.local/ns/itsm/sa/postgres-backup`.

```powershell
kubectl apply -k k8s
kubectl get cronjob,pvc -n itsm
```

## B3. First run

Don't wait for the schedule, start a Job from the CronJob:

```powershell
kubectl create job postgres-backup-manual -n itsm --from=cronjob/postgres-backup
kubectl wait --for=condition=complete job/postgres-backup-manual -n itsm --timeout=300s
kubectl logs -n itsm job/postgres-backup-manual
```

Expected: `dumped itsm: ...`, `dumped keycloak: ...`, then the file list.

If it hangs and then fails: it's almost always the way to Postgres. Look at the
ztunnel log (`Select-String "postgres-backup"`), as in
`authorization-policies.md` A4: `policy rejection` means the AuthorizationPolicy,
a timeout means a NetworkPolicy.

```powershell
kubectl delete job postgres-backup-manual -n itsm
```

## B4. Copy off the cluster

**The short way**, once the steps below are understood:

```powershell
scripts/backup-download.ps1 -Destination <backup-folder>
```

It does what this section does by hand, for the newest set (all dumps with the
latest timestamp): a helper pod that mounts the backup PVC **read-only** (no
network, no credentials), `kubectl cp`, a size check, `age -e -i`, a decrypt
check against the original's hash, then it deletes the plaintext and the pod.
It refuses a destination inside the repo and skips a set that's already
there. The `-KeyFile` parameter defaults to `$env:APPDATA\sops\age\keys.txt`.

The manual way, step by step (and the helper pod for B5 and B6, which needs
the superuser credentials to restore):

The backup PVC is only reachable through a pod. A helper pod for B4 to B6:
same label and service account as the CronJob (so the policies let it through),
the backup PVC mounted, and the **superuser** credentials, because B5 and B6
restore:

```powershell
@'
apiVersion: v1
kind: Pod
metadata:
  name: postgres-backup-shell
  namespace: itsm
  labels: { app: postgres-backup }
spec:
  serviceAccountName: postgres-backup
  automountServiceAccountToken: false
  securityContext:
    runAsNonRoot: true
    runAsUser: 70
    runAsGroup: 70
    seccompProfile: { type: RuntimeDefault }
  containers:
    - name: shell
      image: postgres:16-alpine
      command: ["sleep", "3600"]
      env:
        - { name: PGHOST, value: postgres }
        - { name: PGDATABASE, value: postgres }
        - name: PGUSER
          valueFrom: { secretKeyRef: { name: itsm-db, key: DB_USER } }
        - name: PGPASSWORD
          valueFrom: { secretKeyRef: { name: itsm-db, key: DB_PASSWORD } }
        - name: ITSM_DB
          valueFrom: { secretKeyRef: { name: itsm-db, key: DB_NAME } }
      securityContext:
        allowPrivilegeEscalation: false
        capabilities: { drop: [ ALL ] }
        readOnlyRootFilesystem: true
      volumeMounts:
        - { name: backup, mountPath: /backup }
        - { name: tmp, mountPath: /tmp }
  volumes:
    - name: backup
      persistentVolumeClaim: { claimName: postgres-backup }
    - name: tmp
      emptyDir: {}
'@ | kubectl apply -f -
kubectl wait --for=condition=ready pod/postgres-backup-shell -n itsm
kubectl exec -n itsm postgres-backup-shell -- ls -l /backup
```

- `sleep 3600`: the pod ends by itself after an hour. Delete it when you're done
  (`kubectl delete pod postgres-backup-shell -n itsm`).
- Not in the kustomization: it holds the superuser password and shouldn't run
  permanently.

**Download and encrypt.** In a folder **outside the repo** (`<backup-folder>`,
e.g. on another drive or a synced cloud folder):

```powershell
cd <backup-folder>
kubectl cp itsm/postgres-backup-shell:/backup/itsm-<timestamp>.dump itsm-<timestamp>.dump
kubectl cp itsm/postgres-backup-shell:/backup/keycloak-<timestamp>.dump keycloak-<timestamp>.dump
age -e -i "$env:APPDATA\sops\age\keys.txt" -o itsm-<timestamp>.dump.age itsm-<timestamp>.dump
age -e -i "$env:APPDATA\sops\age\keys.txt" -o keycloak-<timestamp>.dump.age keycloak-<timestamp>.dump
Remove-Item itsm-<timestamp>.dump, keycloak-<timestamp>.dump
```

- **Relative local paths** for `kubectl cp`: a Windows path like `C:\...` is
  read as `<pod>:<path>`.
- **Encrypt**: the dumps contain the Keycloak realm with password hashes, OTP
  secrets and the client secret. `age -e -i <key file>` encrypts to the public
  key of your existing age key, the same one SOPS uses.
- **Decrypt** for a restore: `age -d -i "$env:APPDATA\sops\age\keys.txt" -o
  itsm-<timestamp>.dump itsm-<timestamp>.dump.age`, then `kubectl cp` it back
  into the helper pod's `/backup`.
- The age key file is the one thing that must not be only on this PC. If it's
  lost, the encrypted backups and the SOPS secrets in git are lost with it.

## B5. Restore test into a scratch database

Restore the latest dumps next to the real databases and compare:

```powershell
kubectl exec -n itsm postgres-backup-shell -- sh -c '
  set -e
  f=$(ls -1t /backup/"$ITSM_DB"-*.dump | head -1); echo "restoring $f"
  createdb restore_itsm
  pg_restore -d restore_itsm --no-owner --exit-on-error "$f"
  echo "tickets live:     $(psql -d "$ITSM_DB" -Atc "select count(*) from itsm.tickets")"
  echo "tickets restored: $(psql -d restore_itsm -Atc "select count(*) from itsm.tickets")"
  f=$(ls -1t /backup/keycloak-*.dump | head -1); echo "restoring $f"
  createdb restore_keycloak
  pg_restore -d restore_keycloak --no-owner --exit-on-error "$f"
  q="select r.name, count(u.id) from realm r left join user_entity u on u.realm_id = r.id group by r.name order by r.name"
  echo "users live:";     psql -d keycloak -Atc "$q"
  echo "users restored:"; psql -d restore_keycloak -Atc "$q"
  dropdb restore_itsm; dropdb restore_keycloak'
```

Expected: the same numbers live and restored. Tickets created after the dump
are missing in the restore, that's the point of a snapshot.

- `--no-owner`: the scratch databases belong to the superuser; owners don't
  matter for a comparison.
- `--exit-on-error`: stop at the first error instead of reporting a hundred.

## B6. The real thing: restore into an empty Postgres

B5 shows that the dumps are readable. B6 shows that the whole system comes back
from them: empty data directory, init scripts, roles from the Secrets, then
the dumps, then the app and Keycloak.

**1. A fresh backup, copied off the cluster** (B3 and B4). If anything goes
wrong below, that's the way back.

**2. Stop everything that uses the database:**

```powershell
kubectl scale deploy/itsm-demo deploy/keycloak -n itsm --replicas=0
kubectl scale deploy/postgres -n itsm --replicas=0
kubectl wait --for=delete pod -l "app in (itsm-demo,keycloak,postgres)" -n itsm --timeout=120s
```

**3. Wipe the data directory.** Not the PVC: deleting it would mean
`kubectl apply -k` to recreate it, which would also start the app and Keycloak
against an empty database. A one-off pod empties it instead:

```powershell
kubectl run postgres-wipe -n itsm --rm -i --restart=Never --image=postgres:16-alpine `
  --overrides='{"spec":{"securityContext":{"runAsNonRoot":true,"runAsUser":70,"runAsGroup":70,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"postgres-wipe","image":"postgres:16-alpine","command":["sh","-c","rm -rf /data/pgdata && ls -la /data"],"securityContext":{"allowPrivilegeEscalation":false,"capabilities":{"drop":["ALL"]}},"volumeMounts":[{"name":"data","mountPath":"/data"}]}],"volumes":[{"name":"data","persistentVolumeClaim":{"claimName":"postgres-data"}}]}}'
```

Expected: an empty listing (only `.` and `..`, maybe `lost+found`).

The pod's `securityContext` meets the Pod Security Standard `restricted` that
`itsm` enforces (`pod-security.md`); without it the API server rejects the
pod.

**4. Start Postgres:** it finds an empty data directory and initializes it, like
on the very first start: `POSTGRES_DB`, then the init scripts (Keycloak's role
and database, the backup role).

```powershell
kubectl scale deploy/postgres -n itsm --replicas=1
kubectl rollout status deploy/postgres -n itsm
kubectl logs -n itsm deploy/postgres | Select-String "CREATE ROLE|CREATE DATABASE|init"
```

**5. Restore** from the helper pod (still running; if not, start it again as in
B4):

```powershell
kubectl exec -n itsm postgres-backup-shell -- sh -c '
  set -e
  pg_restore -d "$ITSM_DB" --exit-on-error "$(ls -1t /backup/"$ITSM_DB"-*.dump | head -1)"
  pg_restore -d keycloak   --exit-on-error "$(ls -1t /backup/keycloak-*.dump | head -1)"
  psql -d "$ITSM_DB" -Atc "select count(*) from itsm.tickets"'
```

Without `--no-owner` this time: the objects get their real owners back. The
Keycloak tables belong to Keycloak's role, which the init script just created
under the same name from the same Secret.

**6. Start the app and Keycloak:**

```powershell
kubectl scale deploy/keycloak deploy/itsm-demo -n itsm --replicas=1
kubectl get pods -n itsm -w
```

**7. Check:**

- App login with your normal user, the tickets are there.
- Flyway in the WildFly log: no new migration, the schema is up to date (the
  history table came back with the dump).
- Admin console through the port-forward (`keycloak-admin.md`): your permanent
  admin with its OTP, the `master` frontend URL still `http://localhost:8190`.
  No bootstrap admin was created: the `master` realm existed again before
  Keycloak started.
- A backup run (B3) works with the backup role the init script just created.

Delete the helper pod: `kubectl delete pod postgres-backup-shell -n itsm`.

## Rebuild

- The CronJob, PVC and policies come with `deploy.ps1`; the Secret with the
  other SOPS Secrets.
- **New cluster from scratch**: `postgres-data` and `postgres-backup` are both
  new and empty. Restore from the encrypted copies on your PC: decrypt (B4),
  copy into the helper pod's `/backup`, then B6 from step 2.

## Compose

Not covered by the CronJob. The data is in `./data/postgres` on your PC. A
manual dump if you need one:

```powershell
docker compose exec postgres sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc -f /tmp/itsm.dump'
docker compose cp postgres:/tmp/itsm.dump itsm.dump
```

## Next

- **Off-site copies**: `<backup-folder>` on a synced cloud folder or a second
  drive, so a lost PC doesn't take the backups with it. Keep the age key
  somewhere else than the backups (e.g. a password manager).
- The app's own database role: done in `postgres-app-role.md`.
