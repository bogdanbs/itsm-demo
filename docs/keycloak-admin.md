# Permanent Keycloak admin

Before:

- The admin console is closed from outside (`gateway-l7-policies.md`): the
  gateway only lets `/realms/itsm/*` and `/resources/*` through.
- Nobody can log in to the `master` realm anyway. The `keycloak-runtime` Secret
  holds bootstrap credentials (`admin-username`, `admin-password`), but Keycloak
  only uses them **when it creates the `master` realm**, i.e. on the very first
  start with an empty database. The database still has the admin from that
  first start, `keyadmin`, with a password nobody knows anymore. Changing the
  Secret afterwards changed nothing in Keycloak.
- A bootstrap admin is a **temporary** admin by design. Keycloak shows a
  warning banner for it. It's meant to set up real admin access and then be
  deleted.

After:

- The admin console is reachable only through `kubectl port-forward`: only
  someone with cluster access (`pods/portforward`) gets to the login page. The
  developer role from `security-setup.md` C1 doesn't have that permission.
- A **named, permanent admin** with a password and OTP (second factor). Its
  password is a person's credential: it goes into a password manager, not into
  git.
- The bootstrap credentials in the Secret stay. They're the way back in: on a
  fresh database Keycloak creates the temporary admin from them, and if access
  is lost, the `bootstrap-admin` command (K2) creates it again.

## K0. Current state

The bootstrap credentials, tried inside the Keycloak pod (`kcadm.sh` is
Keycloak's admin CLI; the env vars come from the Secret, so the password
doesn't pass through your shell):

```powershell
kubectl exec -n itsm deploy/keycloak -- sh -c `
  '/opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config --server http://localhost:8080 --realm master --user "$KC_BOOTSTRAP_ADMIN_USERNAME" --password "$KC_BOOTSTRAP_ADMIN_PASSWORD"; rm -f /tmp/kcadm.config'
```

Expected: `Invalid user credentials [invalid_grant]`.

Who is admin in `master`? Straight from the database:

```powershell
@'
select u.username, to_timestamp(u.created_timestamp/1000) as created
from user_entity u join realm r on r.id = u.realm_id where r.name = 'master';
'@ | kubectl exec -i -n itsm deploy/postgres -- sh -c 'psql -U "$POSTGRES_USER" -d keycloak'
```

Expected: one row, `keyadmin`, created on the day the database was set up.

## K1. Admin console through port-forward

Keycloak builds every URL of the admin console from `--hostname`
(`https://keycloak.itsm.test`), which the gateway now blocks for `/admin`.
`--hostname-admin` gives the admin console its own address. Keycloak then
uses it for the console's redirects, its CSS/JS and its calls to the admin REST
API.

In `k8s/30-keycloak.yaml`, in the `args`, right after the existing
`--hostname`:

```yaml
            - --hostname-admin=http://localhost:8190   # admin console via kubectl port-forward
```

Port 8190 because Compose's Keycloak already uses 8180 on Windows.

- A full URL with scheme is required (and `--hostname` must be a URL too, which
  it is).
- `http`, not `https`: the port-forward ends inside the pod on Keycloak's HTTP
  port, there's no TLS in between. The connection from your PC to the pod goes
  through the Kubernetes API (TLS). Keycloak sees the request coming from
  `127.0.0.1`. The `master` realm requires HTTPS only for "external" addresses
  (`sslRequired: external`), so plain HTTP from localhost is accepted.
- A runtime option: no image rebuild, `--optimized` stays.

```powershell
kubectl apply -k k8s
kubectl rollout status deploy/keycloak -n itsm
kubectl port-forward -n itsm deploy/keycloak 8190:8080
```

Leave the port-forward running in its own terminal, open
`http://localhost:8190/admin/` in the browser.

Expected: the login page of the `master` realm, with an address starting with
`http://localhost:8190/realms/master/...`.

**Logging in doesn't work yet, for two reasons:**

- Nobody knows a valid password (K2 fixes that).
- The login form itself posts to
  `https://keycloak.itsm.test/realms/master/login-actions/...`, which the
  gateway blocks with `403`. `--hostname-admin` only moves the admin console
  (its page, CSS/JS, admin REST API), not the login pages of the `master` realm:
  those still use the frontend URL from `--hostname`. Check it without a
  browser:

  ```powershell
  curl.exe -s http://localhost:8190/realms/master/.well-known/openid-configuration | Select-String -Pattern '"authorization_endpoint":"[^"]+"' -AllMatches | ForEach-Object { $_.Matches.Value }
  ```

  Expected for now: `https://keycloak.itsm.test/realms/master/...`. K2 gives
  the `master` realm its own frontend URL.

- The port-forward doesn't go through the gateway, ztunnel or Calico: the
  kubelet connects to `localhost:8080` inside the pod. That's why neither the
  gateway policy nor the NetworkPolicies are in the way.
- From outside nothing changed: `https://keycloak.itsm.test/admin/master/console/`
  still returns `403`.
- If `http://localhost:8190/admin/` already redirects to
  `https://keycloak.itsm.test/...`, check the args: the pod must have restarted
  with `--hostname-admin`.

## K2. Recover access: a temporary admin

`kc.sh bootstrap-admin user` creates a temporary admin in an existing database.
It starts its own Keycloak process against the database, so **the server must
be stopped** while it runs. It's run with the same database options as the
server.

The temporary admin gets the credentials from the `keycloak-runtime` Secret
(the user `itsm-admin` doesn't exist in `master` yet, so no conflict). That
way the Secret's credentials work again, as a temporary admin.

**Stop Keycloak:**

```powershell
kubectl scale deploy/keycloak -n itsm --replicas=0
kubectl wait --for=delete pod -l app=keycloak -n itsm --timeout=120s
```

The app's login doesn't work during this step.

**Run the command as a one-off Job.** Not in the kustomization, applied once:

```powershell
$kcImage = kubectl get deploy keycloak -n itsm -o jsonpath='{.spec.template.spec.containers[0].image}'
@"
apiVersion: batch/v1
kind: Job
metadata:
  name: keycloak-bootstrap-admin
  namespace: itsm
spec:
  backoffLimit: 0
  ttlSecondsAfterFinished: 600
  template:
    metadata:
      labels: { app: keycloak }
    spec:
      serviceAccountName: keycloak
      automountServiceAccountToken: false
      restartPolicy: Never
      securityContext:
        runAsNonRoot: true
        seccompProfile: { type: RuntimeDefault }
      containers:
        - name: bootstrap-admin
          image: $kcImage
          imagePullPolicy: Never
          args:
            - bootstrap-admin
            - user
            - --username:env
            - TEMP_ADMIN_USERNAME
            - --password:env
            - TEMP_ADMIN_PASSWORD
            - --no-prompt
            - --optimized
          securityContext:
            allowPrivilegeEscalation: false
            capabilities: { drop: [ ALL ] }
            readOnlyRootFilesystem: true
          env:
            - { name: KC_DB_URL_HOST, value: postgres }
            - { name: KC_DB_URL_DATABASE, value: keycloak }
            - name: KC_DB_USERNAME
              valueFrom: { secretKeyRef: { name: keycloak-runtime, key: db-username } }
            - name: KC_DB_PASSWORD
              valueFrom: { secretKeyRef: { name: keycloak-runtime, key: db-password } }
            - name: TEMP_ADMIN_USERNAME
              valueFrom: { secretKeyRef: { name: keycloak-runtime, key: admin-username } }
            - name: TEMP_ADMIN_PASSWORD
              valueFrom: { secretKeyRef: { name: keycloak-runtime, key: admin-password } }
          volumeMounts:
            - { name: data, mountPath: /opt/keycloak/data }
            - { name: tmp, mountPath: /tmp }
      volumes:
        - { name: data, emptyDir: {} }
        - { name: tmp, emptyDir: {} }
"@ | kubectl apply -f -

kubectl wait --for=condition=complete job/keycloak-bootstrap-admin -n itsm --timeout=180s
kubectl logs -n itsm job/keycloak-bootstrap-admin | Select-String -Pattern "admin|ERROR"
```

- **`app: keycloak` and `sa/keycloak`**: the Job pod needs the same network
  access as Keycloak. The NetworkPolicies select by the label (DNS, Postgres
  on 15008), the AuthorizationPolicy on Postgres by the identity
  (`sa/keycloak`). The label also puts the pod behind the `keycloak` Service
  while it runs; harmless, Keycloak is stopped anyway.
- **`@"..."@`** (double quotes): PowerShell fills in `$kcImage`, the image with
  the tag currently deployed. `imagePullPolicy: Never` as in the Deployment.
- **Same securityContext as Keycloak**, with `data` and `tmp` as `emptyDir`
  (read-only root filesystem).
- **`--username:env NAME`**: the option reads the value from that environment
  variable. Neither value appears in the args or in `kubectl get job -o yaml`.
  The variables have their own names (`TEMP_ADMIN_*`), not `KC_...`: Keycloak
  reads `KC_` variables as its own options.
- **`--optimized`**: skip the build check (the image is already built, as for
  `start --optimized`). Only options that the `bootstrap-admin user` command
  knows are allowed: `--cache=local` from the Deployment is rejected
  (`Option: '--cache' not valid for command user`).
- `ttlSecondsAfterFinished`: Kubernetes deletes the Job 10 minutes after it
  finished.

Expected in the log: a line saying the temporary admin user was created.

**Start Keycloak again:**

```powershell
kubectl scale deploy/keycloak -n itsm --replicas=1
kubectl rollout status deploy/keycloak -n itsm
```

The K0 `kcadm.sh` test now logs in: only the line `Logging into ... as user
itsm-admin of realm master`, no error.

**Frontend URL of the `master` realm.** A realm can have its own frontend URL,
which overrides `--hostname` for that realm: its login pages, endpoints and the
`iss` of its tokens. Only admins use `master`, so it gets the port-forward
address. With `kcadm.sh` inside the pod (it logs in with a direct token
request on `localhost:8080`, no login form, no gateway):

```powershell
kubectl exec -n itsm deploy/keycloak -- sh -c `
  'kc=/opt/keycloak/bin/kcadm.sh; c="--config /tmp/kcadm.config"; $kc config credentials $c --server http://localhost:8080 --realm master --user "$KC_BOOTSTRAP_ADMIN_USERNAME" --password "$KC_BOOTSTRAP_ADMIN_PASSWORD" && $kc update realms/master $c -s attributes.frontendUrl=http://localhost:8190 && $kc get realms/master $c | grep frontendUrl; rm -f /tmp/kcadm.config'
```

Expected after the `Logging into ...` line: `"frontendUrl" : "http://localhost:8190"`.
(`--fields attributes.frontendUrl` doesn't work for a single attribute: it
prints `{ }`.)

Restart the port-forward (the pod is new) and repeat the `.well-known` check
from K1. Expected:
`http://localhost:8190/realms/master/protocol/openid-connect/auth`.

- The `itsm` realm keeps `https://keycloak.itsm.test`: the app and its users
  are not affected.
- The setting is stored in the database, like the realm itself. A fresh
  database needs it again (see Rebuild).

## K3. The permanent admin

Restart the port-forward (the pod is new), open `http://localhost:8190/admin/`,
log in with the Secret's credentials. A yellow banner says you're logged in as
a temporary admin.

**Create the admin** (realm `master`, Users → Add user):

- Username: `<admin-name>`, a name for a person, not `admin`.
- Email, first and last name: optional.
- Required user actions: **Configure OTP**.
- Create, then the tab **Credentials** → Set password: `<admin-password>`
  (from your password manager), **Temporary: off**.
- Tab **Role mapping** → Assign role → filter by realm roles → `admin`.

The realm role `admin` of `master` gives full admin rights over all realms.

**Log in as the new admin** in a private browser window
(`http://localhost:8190/admin/`): Keycloak asks for the OTP setup. Scan the QR
code with an authenticator app, enter the code. No banner this time.

**Delete the old admins**, as the new admin, in Users of `master`:

- `itsm-admin` (the temporary one from K2)
- `keyadmin` (the one from the first start, password unknown)

Keycloak doesn't let you delete the user you're logged in as, so this proves
the new admin works.

## K4. Check

```powershell
@'
select u.username, to_timestamp(u.created_timestamp/1000) as created
from user_entity u join realm r on r.id = u.realm_id where r.name = 'master';
'@ | kubectl exec -i -n itsm deploy/postgres -- sh -c 'psql -U "$POSTGRES_USER" -d keycloak'
```

Expected: only `<admin-name>`.

- The K0 `kcadm.sh` test: `invalid_grant` again. That's correct: the temporary
  admin is gone, the Secret's credentials are only for the next recovery.
- `https://keycloak.itsm.test/admin/master/console/`: still `403`.
- The app: login, ticket page, logout.

## Rebuild

- **Fresh database** (new cluster, deleted PVC): Keycloak creates the `master`
  realm on its first start, with the temporary admin from the Secret
  (`KC_BOOTSTRAP_ADMIN_*`). Then the frontend URL from K2 (the `kcadm.sh`
  command, the temporary admin works at that point) and K3.
- **Access lost** (password or OTP device): K2, then K3.

## Compose

Nothing changes: Keycloak runs in dev mode with `keyadmin` from `.env`, admin
console on the local port, no gateway in front.

## Next

- **Admin account policy**: e.g. a shorter SSO session for `master`
  (Realm settings → Sessions), so the admin console logs out after a short
  idle time.
- **Admin events**: Realm settings → Events → Admin events, to record who
  changed what in the realms.
