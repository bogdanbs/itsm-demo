# Kustomize: one apply for the whole k8s setup

Before: `kubectl apply -f k8s/` plus a separate
`kubectl create configmap keycloak-realm ... | kubectl apply -f -` for the realm
file. Forgetting the second step leaves a stale realm in the cluster (that's how the
duplicate `demo` user crash happened).

With a `kustomization.yaml`, `kubectl apply -k k8s/` applies the manifests **and**
generates the ConfigMap from the realm file. Kustomize is built into `kubectl`;
nothing to install.

What the `configMapGenerator` adds:

- The ConfigMap is named `keycloak-realm-<hash of the content>`, and Kustomize
  rewrites every reference to it (here: the projected volume in `30-keycloak.yaml`).
- A changed realm file → new name → changed pod template → Keycloak is redeployed
  automatically. No `rollout restart`.

Secrets are not part of it: they keep coming from SOPS (`encrypted-secrets.md`).

## K1. Move the realm file under `k8s/`

Kustomize reads files only inside the kustomization folder (`../` is refused:
"security; file ... is not in or below ..."). So the shared realm file moves:

```powershell
git mv infrastructure/keycloak/itsm-realm.json k8s/keycloak/itsm-realm.json
```

Compose uses the same file, so its mount changes in `docker-compose.yml`:

```yaml
      - ./k8s/keycloak/itsm-realm.json:/opt/keycloak/data/import/itsm-realm.json:ro
```

## K2. `k8s/kustomization.yaml`

```yaml
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - 00-namespace.yaml
  - 10-postgres.yaml
  - 20-app.yaml
  - 30-keycloak.yaml
  - 40-ingress.yaml
  - 50-rbac.yaml
configMapGenerator:
  - name: keycloak-realm
    namespace: itsm
    files:
      - itsm-realm.json=keycloak/itsm-realm.json
```

- `itsm-realm.json=` sets the key (= file name in the mounted volume); without it the
  key would also be `itsm-realm.json`, but explicit is clearer.
- `30-keycloak.yaml` keeps `configMap: { name: keycloak-realm }`: Kustomize replaces
  it with the hashed name in its output.
- `kubectl apply -f k8s/` no longer works once this file exists (it tries to send
  `kind: Kustomization` to the API server): from now on always `-k`.

## K3. Preview

```powershell
kubectl kustomize k8s | Select-String keycloak-realm     # ConfigMap and volume: same hashed name
kubectl apply -k k8s --dry-run=server
```

Expected in the dry run: `configmap/keycloak-realm-<hash> created`,
`deployment.apps/keycloak configured`, the rest `unchanged`.
(`itsm-demo` may show `configured` too without changing anything: its generation
stays the same. Kustomize re-serialises the manifest; the patch is empty.)

## K4. Apply and clean up

```powershell
kubectl apply -k k8s
kubectl rollout status deploy/keycloak -n itsm
kubectl delete configmap keycloak-realm -n itsm   # the old, unhashed one
```

## Deploying from now on

```powershell
Get-ChildItem secrets/k8s/*.sops.yaml | ForEach-Object { sops decrypt $_.FullName | kubectl apply -f - }
kubectl apply -k k8s
```

## Caveats

- **Old ConfigMaps stay.** Each realm change leaves the previous
  `keycloak-realm-<hash>` behind (`apply` never deletes). Clean up now and then:
  `kubectl get configmap -n itsm`, delete the unused ones.
- **Keycloak still skips an existing realm.** The automatic redeploy makes Keycloak
  *see* the new file, but `--import-realm` ignores a realm that already exists in the
  database (k8s Keycloak persists in Postgres). Realm changes still need the admin
  console, or deleting the realm before the redeploy
  (`keycloak-realm-and-compose-login.md`).
- Overlays (`base/` + `overlays/dev`, `overlays/prod`) would be the next step if the
  environments diverged; not needed for one cluster.
