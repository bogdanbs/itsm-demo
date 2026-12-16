# Keycloak realm and login in both environments

Goal: Kubernetes and Compose both run the full application, login included, from
one realm definition. Placeholders like `<client-secret>` stand for real values,
which never go into git.

| | Kubernetes | Compose |
|---|---|---|
| App URL (browser) | `http://itsm.itsm.test/itsm-demo/` | `http://localhost:8090/itsm-demo/` |
| Keycloak URL (browser and app) | `http://keycloak.itsm.test` | `http://host.docker.internal:8081` (step 3) |
| Realm file | ConfigMap `keycloak-realm`, created from the shared file | bind mount of `infrastructure/keycloak/` |
| Keycloak database | Postgres (persistent) | built-in dev database (fresh on each new container) |

## 1. Fix the realm file for Compose ✅

`infrastructure/keycloak/itsm-realm.json` had the `itsm-web` client in the WildFly
OIDC client format (`client-id`, `provider-url`, `ssl-required`, ...), which
Keycloak rejects: `Unrecognized field "client-id" (class ClientRepresentation)`.
A Keycloak client uses `clientId`, `publicClient`, `redirectUris`, etc.

## 2. One realm file for both environments

### 2a. Placeholders in the realm file ✅

Keycloak fills in `${VAR}` (or `${VAR:default}`) from its environment variables
during the import. In `infrastructure/keycloak/itsm-realm.json`, `itsm-web` client:

```json
      "secret": "${ITSM_WEB_CLIENT_SECRET}",
      "redirectUris": ["${ITSM_BASE_URL}/itsm-demo/*"],
      "webOrigins": ["${ITSM_BASE_URL}"],
```

Setting the secret in the realm means Keycloak no longer generates one that has to
be copied into the app's configuration: both sides get it from the same place.

### 2b. Compose ✅

`.env`:

```
ITSM_OIDC_CLIENT_SECRET=<client-secret>
ITSM_KC_ADMIN_PASSWORD=<keycloak-admin-password>
```

`docker-compose.yml`, `keycloak` service:

```yaml
    environment:
      ITSM_BASE_URL: http://localhost:8090
      ITSM_WEB_CLIENT_SECRET: ${ITSM_OIDC_CLIENT_SECRET:?set ITSM_OIDC_CLIENT_SECRET in .env}
      KC_BOOTSTRAP_ADMIN_USERNAME: keyadmin
      KC_BOOTSTRAP_ADMIN_PASSWORD: ${ITSM_KC_ADMIN_PASSWORD:?set ITSM_KC_ADMIN_PASSWORD in .env}
```

The bootstrap admin is needed to log into the admin console at all; the Compose
Keycloak had none so far.

Generate a random secret, e.g. in PowerShell:
`[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))`

### 2c. Kubernetes ✅

Create the ConfigMap from the shared file instead of the copy in
`k8s/30-keycloak.yaml` (remove the `ConfigMap` document from that file):

```powershell
kubectl create configmap keycloak-realm -n itsm --from-file=itsm-realm.json=infrastructure/keycloak/itsm-realm.json --dry-run=client -o yaml | kubectl apply -f -
```

`--from-file` takes the whole file as one value; the key (`itsm-realm.json`) is
the file name in the mounted folder. `--dry-run=client -o yaml` only prints the
ConfigMap; `kubectl apply -f -` reads it from the pipe (`-` = standard input).
That makes the command work for both creating and updating. If `apply` just
waits for input, the pipe isn't reaching it: see [windows-shell.md](windows-shell.md).

Run it from the project root (relative path) after **every** change to the realm
file: Kubernetes doesn't read the file, only the ConfigMap. Check what the cluster
has: `kubectl get configmap keycloak-realm -n itsm -o yaml`.

Keycloak container in `k8s/30-keycloak.yaml`, add to `env`:

```yaml
            - name: ITSM_BASE_URL
              value: http://itsm.itsm.test
            - name: ITSM_WEB_CLIENT_SECRET
              valueFrom:
                secretKeyRef: { name: itsm-oidc, key: client-secret }
```

The same `itsm-oidc` Secret already feeds `OIDC_CLIENT_SECRET` to the app, so
Keycloak and the app can't disagree on the secret.

**The import only runs for a realm that doesn't exist yet.** The Kubernetes
Keycloak keeps its data in Postgres, so the existing `itsm` realm stays as it is
and the changed file is ignored (`Realm 'itsm' already exists. Import skipped`).
To re-import: delete the `itsm` realm in the admin console (realm settings →
Action → Delete), then `kubectl rollout restart deploy/keycloak -n itsm`.

Alternative for later: Kustomize `configMapGenerator` (`kubectl apply -k`) generates
the ConfigMap declaratively. Kustomize only reads files inside the folder of the
`kustomization.yaml`, so the realm file would have to move below `k8s/` (and the
Compose mount follow it).

### 2d. Verify ✅

- Compose: `docker compose up -d --force-recreate keycloak`, then in the admin
  console (`http://localhost:8081`), realm `itsm` → Clients → `itsm-web`: the
  redirect URI shows `http://localhost:8090/itsm-demo/*`, the Credentials tab shows
  the secret from `.env`.
- Kubernetes: same check at `http://keycloak.itsm.test` after the re-import, with
  `http://itsm.itsm.test/...`; login to the app still works.
- Deleting the realm for the re-import also deletes users created in the admin
  console: see 2e.

### 2e. Users in a separate file (not in git)

Keycloak imports users from `<realm>-users-<n>.json` files next to the realm file,
together with the realm:

```
/opt/keycloak/data/import/
  itsm-realm.json        realm, roles, clients (shared file, in git, no passwords)
  itsm-users-0.json      users with roles and passwords (secrets-local/, not in git)
```

One user file per environment, like the credential stores:

- Kubernetes: `secrets-local/keycloak/itsm-users-0.json`
- Compose: `secrets-local/compose/itsm-users-0.json`

Move the `demo` user out of the realm file into the user files as well: its
password is in the realm file, and therefore in git.

#### Writing the user file by hand

```json
{
  "realm": "itsm",
  "users": [
    {
      "username": "alice",
      "createdTimestamp": 1797379200000,
      "enabled": true,
      "emailVerified": true,
      "firstName": "Alice",
      "lastName": "Tester",
      "email": "alice@example.test",
      "credentials": [{ "type": "password", "value": "<password>", "temporary": false }],
      "realmRoles": ["ITSM_READ", "ITSM_WRITE"]
    }
  ]
}
```

Keycloak hashes clear-text passwords during the import.

Fields every user should have:

- **`createdTimestamp`** (milliseconds since 1970). Keycloak sets it only for users
  created through the admin console or API; on import it takes the value from the
  file, and without one it stores nothing: the admin console shows an invalid
  creation date, and the field can't be edited there. Set it once when adding the
  user to the file: `[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()`. It then
  stays the same across re-imports and environments (filling it automatically at
  import time would need a wrapper around Keycloak's start command: not worth it).
- **`email`, `firstName`, `lastName`.** Since Keycloak 24 the user profile requires
  them by default; a user without them is asked to fill them in at the first login
  ("Update account information"), and asked again after every re-import.

Fixing users that already exist without a creation date: re-import (delete the
realm, restart Keycloak / recreate the Compose container). Editing
`user_entity.created_timestamp` in Keycloak's database works too, followed by
Realm settings → Action → Clear user cache, but changes Keycloak's data behind its
back.

#### Exporting users from a running Keycloak

The admin console's "Partial export" leaves users out; `kc.sh export` includes
them, with hashed passwords:

```powershell
kubectl exec -n itsm deploy/keycloak '--' /opt/keycloak/bin/kc.sh export --dir /tmp/export --realm itsm --users different_files
kubectl cp itsm/<keycloak-pod>:/tmp/export ./secrets-local/keycloak-export
```

This writes `itsm-realm.json` and `itsm-users-0.json`. Keep only the user file;
the realm file in git stays the source for realm, roles and clients. The export
starts a second Keycloak process against the same database: run it while nothing
important is going on.

#### Compose

Mount the two files individually instead of the whole folder:

```yaml
    volumes:
      - ./infrastructure/keycloak/itsm-realm.json:/opt/keycloak/data/import/itsm-realm.json:ro
      - ./secrets-local/compose/itsm-users-0.json:/opt/keycloak/data/import/itsm-users-0.json:ro
```

A file can't be mounted into a folder that is itself a read-only bind mount:
Docker has to create an empty file there as the mount point, and fails with
`make mountpoint ... read-only file system`. Without `:ro` on the folder it would
succeed, but create that empty file in `infrastructure/keycloak/` on the host.

`docker compose up -d --force-recreate keycloak` imports realm and users again.

#### Kubernetes

User file as a Secret (it contains passwords):

```powershell
kubectl create secret generic keycloak-users -n itsm --from-file=itsm-users-0.json=secrets-local/keycloak/itsm-users-0.json --dry-run=client -o yaml | kubectl apply -f -
```

Combine the ConfigMap and the Secret into one folder with a `projected` volume in
`k8s/30-keycloak.yaml` (the container's `volumeMounts` stays the same):

```yaml
      volumes:
        - name: realm
          projected:
            sources:
              - configMap: { name: keycloak-realm }
              - secret: { name: keycloak-users }
```

Users are imported only together with a new realm: delete the `itsm` realm and
restart Keycloak (see 2c) for a changed user file to take effect. For a one-off
user, creating it in the admin console is simpler, but it is lost at the next
re-import unless it is also added to the user file.

#### Pitfall: the same user in the realm file and the user file

If a user is in both files, Keycloak creates it from the realm file and then
again from the user file. The import fails as a whole and Keycloak exits
(`CrashLoopBackOff` in Kubernetes):

```
ERROR: duplicate key value violates unique constraint "uk_ru8tt6t700s9v50bu18ws5ha6"
  Detail: Key (realm_id, username)=(..., demo) already exists.
```

Typical cause: the user was removed from the local realm file, but the ConfigMap
in the cluster still has the old version (see 2c: rerun the `kubectl create
configmap ...` command). The failed import is rolled back completely, so there is
no half-imported realm to clean up: fix the ConfigMap, then
`kubectl delete pod -n itsm <crashing-keycloak-pod>` to skip the restart back-off.

## 3. Login in Compose ✅

### Why one address for Keycloak

The browser is redirected to Keycloak for the login, and the app calls Keycloak
directly (metadata, token exchange, keys). Keycloak writes its own address into
the tokens as issuer, and the app (`src/main/webapp/WEB-INF/oidc.json`) only
accepts tokens whose issuer matches `OIDC_PROVIDER_URL`. So browser and app must
reach Keycloak under the same URL.

In Compose the browser sees `localhost:8081`, the app container sees
`keycloak:8080`: no match. `host.docker.internal` resolves on both sides: Docker
Desktop puts it into the Windows hosts file (pointing to the PC's LAN IP) and
into every container. Through the published port `8081` it reaches Keycloak.

(`keycloak.itsm.test` is not an option: on the PC it points to the minikube tunnel.)

### Changes in `docker-compose.yml`

`keycloak` service, tell Keycloak its public address:

```yaml
    command: ["start-dev", "--import-realm", "--hostname=http://host.docker.internal:8081"]
```

`itsm-service`, add to `environment`:

```yaml
      OIDC_PROVIDER_URL: http://host.docker.internal:8081/realms/itsm
      OIDC_CLIENT_SECRET: ${ITSM_OIDC_CLIENT_SECRET:?set ITSM_OIDC_CLIENT_SECRET in .env}
```

`ITSM_OIDC_CLIENT_SECRET` is the same `.env` value that Keycloak puts into the
`itsm-web` client (2b), so both sides agree.

On Linux (no Docker Desktop), containers don't know `host.docker.internal`; add to
`itsm-service`: `extra_hosts: ["host.docker.internal:host-gateway"]`.

### Apply and verify

```powershell
docker compose up -d --force-recreate keycloak itsm-service
```

- `http://host.docker.internal:8081/realms/itsm/.well-known/openid-configuration`
  in the browser: `"issuer"` is `http://host.docker.internal:8081/realms/itsm`.
- `http://localhost:8090/itsm-demo/` → redirect to the Keycloak login at
  `host.docker.internal:8081` → back to the app, logged in.
- Admin console from now on at `http://host.docker.internal:8081`.
