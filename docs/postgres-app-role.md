# A separate database role for the app

Before: WildFly connects to Postgres as `itsm`, the role from `POSTGRES_USER`.
That role is the **superuser** the Postgres image creates on the first start.
Flyway runs with the same datasource at app start. A compromised app (SQL
injection, a deserialization bug, a malicious dependency) would have
superuser rights:

- read and change the `keycloak` database (users, password hashes, client
  secrets);
- create roles, change passwords;
- run shell commands on the database server (`COPY ... TO PROGRAM`).

After: the app logs in as **`itsm_app`**, an ordinary role that owns only the
schema `itsm` (and everything in it). Flyway uses it too: as the owner it may
create and change tables in its own schema. Nothing outside that schema.

| Role | Used by | Rights |
|---|---|---|
| `itsm` (superuser) | Postgres itself, the init scripts, you via `kubectl exec`, the restore helper pod | everything |
| `itsm_app` | WildFly: the app and Flyway | owner of schema `itsm`; may create schemas in database `itsm` |
| Keycloak's role | Keycloak | owner of database `keycloak` |
| the backup role | the backup CronJob | read everything (`pg_read_all_data`) |

The superuser password then remains only in the `itsm-db` Secret, not in the
app's credential store.

What changes:

- a new Secret `itsm-db-app` (name and password of `itsm_app`);
- a new init script `init-app-role.sh`, for fresh databases and run once by
  hand;
- a one-off ownership transfer of the existing schema `itsm`;
- the credential store: `db-password` becomes the password of `itsm_app`;
- `k8s/20-app.yaml`: `DB_USER` from the new Secret.

No Java code changes: Flyway takes the datasource's user.

## R0. Current state

Who is connected to database `itsm`, and is it a superuser:

```powershell
@'
select a.usename, r.rolsuper, count(*)
from pg_stat_activity a join pg_roles r on r.rolname = a.usename
where a.datname = current_database() group by 1, 2;
select nspname, pg_get_userbyid(nspowner) as owner from pg_namespace where nspname = 'itsm';
'@ | kubectl exec -i -n itsm deploy/postgres -- sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
```

Expected: the app's pooled connections as `itsm` with `rolsuper = t` (your own
`psql` session counts too); the schema `itsm` owned by `itsm`.

## R1. The Secret

Generate the password once and keep it in the PowerShell session: R4 needs the
same value for the credential store.

```powershell
$pw = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
kubectl create secret generic itsm-db-app -n itsm --from-literal=username=itsm_app --from-literal=password="$pw" --dry-run=client -o yaml > secrets-local/itsm-db-app.yaml
sops encrypt --filename-override secrets/k8s/itsm-db-app.sops.yaml --output secrets/k8s/itsm-db-app.sops.yaml secrets-local/itsm-db-app.yaml
sops decrypt secrets/k8s/itsm-db-app.sops.yaml | kubectl apply -f -
```

If the session is gone before R4, read the password back:

```powershell
$pw = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String((sops decrypt --extract '["data"]["password"]' secrets/k8s/itsm-db-app.sops.yaml)))
```

## R2. The role

New file `k8s/postgres/init-app-role.sh`:

```sh
# Runs once on an empty data directory (postgres image entrypoint), and can be
# run by hand in the running pod. Creates the app's own role (no superuser).
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v app_user="$APP_DB_USERNAME" -v app_pass="$APP_DB_PASSWORD" -v db="$POSTGRES_DB" <<'EOSQL'
CREATE ROLE :"app_user" LOGIN PASSWORD :'app_pass';
GRANT CREATE ON DATABASE :"db" TO :"app_user";
EOSQL
```

- **`GRANT CREATE ON DATABASE`**: lets the role create schemas in database
  `itsm`, and nothing else. On a fresh database Flyway creates the schema
  `itsm` itself (`schemas("itsm")` in `FlywayMigrationRunner`), and the role
  that creates it owns it. `CONNECT` doesn't need a grant: every role has it by
  default.
- **Init scripts run in alphabetical order**: `init-app-role.sh`,
  `init-backup-role.sh`, `init-keycloak-db.sh`. They don't depend on each other.

In `kustomization.yaml`, the third file for the `postgres-init` ConfigMap:

```yaml
      - init-app-role.sh=postgres/init-app-role.sh
```

In `k8s/10-postgres.yaml`, the two variables for the script (next to
`BACKUP_DB_USERNAME`/`BACKUP_DB_PASSWORD`):

```yaml
            - name: APP_DB_USERNAME
              valueFrom: { secretKeyRef: { name: itsm-db-app, key: username } }
            - name: APP_DB_PASSWORD
              valueFrom: { secretKeyRef: { name: itsm-db-app, key: password } }
```

```powershell
kubectl apply -k k8s
kubectl rollout status deploy/postgres -n itsm
kubectl exec -n itsm deploy/postgres -- sh /docker-entrypoint-initdb.d/init-app-role.sh
```

Expected: `CREATE ROLE`, `GRANT`. The app keeps running as `itsm` for now.

## R3. Transfer the schema to `itsm_app`

Only for this existing database (a fresh one gets it right from the start, see
R2). As the superuser through the socket:

```powershell
@'
select set_config('itsm.app_user', :'app_user', false);
alter schema itsm owner to :"app_user";
do $$
declare t record;
begin
  for t in select c.relname from pg_class c join pg_namespace n on n.oid = c.relnamespace
           where n.nspname = 'itsm' and c.relkind in ('r', 'p')
  loop
    execute format('alter table itsm.%I owner to %I', t.relname, current_setting('itsm.app_user'));
  end loop;
end $$;
select c.relname, c.relkind, pg_get_userbyid(c.relowner) as owner
from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = 'itsm' order by 2, 1;
'@ | kubectl exec -i -n itsm deploy/postgres -- sh -c 'psql -v ON_ERROR_STOP=1 -v app_user="$APP_DB_USERNAME" -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
```

`-v app_user="$APP_DB_USERNAME"`: the role name comes from the pod's
environment (the Secret), as in the init script.

Expected: every row owned by `itsm_app`: the tables `tickets` and
`flyway_schema_history` (`r`), their indexes (`i`).

- **Tables only**: indexes, and sequences that belong to a column, follow their
  table. The schema has no functions, views or separate sequences (the IDs are
  UUIDs).
- **`set_config`/`current_setting`**: psql variables (`:"app_user"`) are not
  replaced inside a `$$ ... $$` block. The value goes in through a session
  setting instead.
- The running app (still `itsm`, superuser) doesn't notice: a superuser may do
  anything, owner or not.

## R4. Switch the app

**The credential store**: `db-password` becomes the password of `itsm_app`.
The store password is in the existing Secret. As in `security-setup.md` D2, with
`$pw` from R1:

```powershell
$cspw = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String((sops decrypt --extract '["data"]["store-password"]' secrets/k8s/itsm-credstore.sops.yaml)))
docker run --rm -e NEW_PW=$pw -e CS_PW=$cspw -v "${PWD}/secrets-local:/work" quay.io/wildfly/wildfly:42.0.0.Final-jdk21 `
  sh -c 'T=/opt/jboss/wildfly/bin/elytron-tool.sh; S=/work/itsm-cs.cs; $T credential-store --location $S --password "$CS_PW" --remove db-password && $T credential-store --location $S --password "$CS_PW" --add db-password --secret "$NEW_PW"'
```

**The `itsm-credstore` Secret** from the changed file, encrypted, applied:

```powershell
kubectl create secret generic itsm-credstore -n itsm --from-file=itsm-cs.cs=secrets-local/itsm-cs.cs --from-literal=store-password="$cspw" --dry-run=client -o yaml > secrets-local/itsm-credstore.yaml
sops encrypt --filename-override secrets/k8s/itsm-credstore.sops.yaml --output secrets/k8s/itsm-credstore.sops.yaml secrets-local/itsm-credstore.yaml
sops decrypt secrets/k8s/itsm-credstore.sops.yaml | kubectl apply -f -
Remove-Variable pw, cspw
```

The running WildFly read the store at startup; nothing changes yet.

**The user** in `k8s/20-app.yaml`, in both places (the `wait-postgres` init
container and the `wildfly` container):

```yaml
            - name: DB_USER
              valueFrom: { secretKeyRef: { name: itsm-db-app, key: username } }
```

```powershell
kubectl apply -k k8s
kubectl rollout status deploy/itsm-demo -n itsm
```

The changed env starts a new pod; the old one keeps serving until the new one
is Ready. If the new one doesn't become Ready, look at the WildFly log for
`password authentication failed` (store and Secret don't match) or
`permission denied` (R3 missed something).

## R5. Check

**Who is connected now** (R0 again): the app's connections as `itsm_app`,
`rolsuper = f`.

**The app**: login, create a ticket and change it (writes), the holiday lookup.
In the WildFly log Flyway reports the schema as up to date: as owner,
`itsm_app` can read and lock `flyway_schema_history`.

**What the role can't do any more**, as `itsm_app` over the network (pod IP,
so the password is checked; see `postgres-backup.md` B1):

```powershell
kubectl exec -n itsm deploy/postgres -- sh -c '
  export PGPASSWORD="$APP_DB_PASSWORD"; h=$(hostname -i)
  psql -h "$h" -U "$APP_DB_USERNAME" -d itsm -Atc "select count(*) from itsm.tickets"
  psql -h "$h" -U "$APP_DB_USERNAME" -d itsm -c "create role intruder"
  psql -h "$h" -U "$APP_DB_USERNAME" -d itsm -c "copy (select 1) to program \$\$id\$\$"
  psql -h "$h" -U "$APP_DB_USERNAME" -d keycloak -c "select count(*) from user_entity"'
```

Expected:

1. the number of tickets;
2. `ERROR: permission denied to create role`;
3. `ERROR: permission denied to COPY to or from an external program`
   (`\$\$id\$\$` reaches Postgres as `$$id$$`, a quoted string; without the
   backslashes the shell would replace `$$` with its process ID);
4. `ERROR: permission denied for table user_entity`. The role can connect to
   the `keycloak` database (every role can, by default), but it can't read
   anything there.

**The backup** still works: the backup role reads everything, whoever owns it.

```powershell
kubectl create job app-role-backup-check -n itsm --from=cronjob/postgres-backup
kubectl wait --for=condition=complete job/app-role-backup-check -n itsm --timeout=300s
kubectl delete job app-role-backup-check -n itsm
```

**The restore** (optional, `postgres-backup.md` B6): the dumps now say
`OWNER TO itsm_app`. On an empty data directory `init-app-role.sh` creates the
role before you restore, so the owners can be set. Worth running once.

## Rebuild

- The Secret comes with the other SOPS Secrets, the init script with
  `deploy.ps1`.
- **Fresh database**: the init script creates `itsm_app`, the app starts, Flyway
  creates the schema `itsm` as `itsm_app`. R3 is not needed.

## Compose

Unchanged: the app still connects as `itsm_user` (superuser) to the Compose
Postgres. It's a local development database; the same split would need the
init script mounted into the Compose Postgres and a new value in the Compose
credential store.

## Next

- **Revoke `CONNECT` from `PUBLIC`** on the `keycloak` and `itsm` databases and
  grant it per role: the app couldn't even connect to `keycloak`. The init
  scripts would need to run in a fixed order (the grants need the roles and
  databases to exist first).
- **A separate migration role**: Flyway as owner, the app with only `SELECT`,
  `INSERT`, `UPDATE`, `DELETE`. A compromised app couldn't `DROP TABLE` either.
  Needs a second credential and its own connection in `FlywayMigrationRunner`.
