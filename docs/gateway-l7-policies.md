# L7 rules at the ingress gateway

Before: the gateway forwards everything for `keycloak.itsm.test` to Keycloak.
That includes the admin console (`/admin/...`) and the `master` realm
(`/realms/master/...`), where the Keycloak administrators log in. Anyone who
can reach the gateway can try passwords there.

After: an AuthorizationPolicy on the Gateway lets through only what the app
and its users need:

| Host | Allowed |
|---|---|
| port 80, any host | everything: the only route there is the redirect to HTTPS |
| `itsm.itsm.test` | every path: the app protects itself (OIDC) |
| `keycloak.itsm.test` | `/realms/itsm/*` (login, tokens, account console), `/resources/*` (CSS, JS, images) |

Everything else gets `403 RBAC: access denied` from the gateway; Keycloak never
sees the request.

Why at the gateway and not in a waypoint: all HTTP traffic to Keycloak comes
through the gateway, the app's own OIDC calls too (it uses
`https://keycloak.itsm.test`). The only direct call inside `itsm` is the
`wait-keycloak` init container. The gateway is an Envoy proxy and enforces L7
policies itself.

The policy goes into `k8s/40-gateway.yaml`, next to the Gateway it targets.

## L0. Current state

From Windows (`-k`: skip the certificate check, it doesn't matter here;
`--path-as-is`: send the path exactly as written):

```powershell
foreach ($p in '/realms/itsm/.well-known/openid-configuration',
               '/admin/master/console/',
               '/realms/master/.well-known/openid-configuration',
               '//admin/master/console/') {
  "$p " + (curl.exe -sk -m 5 --path-as-is -o NUL -w "%{http_code}" "https://keycloak.itsm.test$p")
}
```

Expected now: `200` for all four. The admin console and the `master` realm are
reachable from outside.

**Look at the last one:** `//admin/master/console/` (double slash) also returns
`200`: Keycloak serves it as `/admin/...`. That's why the policy below is an
allow-list. A DENY rule on `/admin/*` wouldn't match `//admin/...`: Istio's
default path normalization (`BASE`) removes `.` and `..` segments, but doesn't
merge slashes. An allow-list doesn't care about such variants: whatever isn't
explicitly allowed is denied.

## L1. The AuthorizationPolicy

In `k8s/40-gateway.yaml`:

```yaml
---
apiVersion: security.istio.io/v1
kind: AuthorizationPolicy
metadata:
  name: itsm-gateway
  namespace: istio-ingress
spec:
  targetRefs:
    - kind: Gateway
      group: gateway.networking.k8s.io
      name: itsm-gateway
  action: ALLOW
  rules:
    - to:                                   # HTTP: only the redirect to HTTPS
        - operation:
            ports: [ "80" ]
    - to:                                   # the app: everything
        - operation:
            hosts: [ itsm.itsm.test, "itsm.itsm.test:*" ]
    - to:                                   # Keycloak: the itsm realm and static files
        - operation:
            hosts: [ keycloak.itsm.test, "keycloak.itsm.test:*" ]
            paths: [ "/realms/itsm/*", "/resources/*" ]
```

- **`targetRefs` on the Gateway**: the gateway's Envoy enforces the policy, at
  L7 (hosts, paths). Same mechanism as the egress waypoint's policy on the
  ServiceEntry.
- **Once an ALLOW policy applies, everything else is denied**, as in
  `authorization-policies.md`. That's why port 80 and the app need their own
  rules, even though they're not what this is about. Without the port-80 rule,
  `http://itsm.itsm.test` would get `403` instead of the redirect.
- **Each `rules` entry is a separate alternative** (OR). Within one `operation`,
  `hosts` and `paths` must both match (AND).
- **`hosts` with and without `:*`**: the policy compares the `Host` header,
  which may contain a port. The match is case-insensitive.
- **`paths` are case-sensitive**, `*` at the end is a prefix match.
- **Not affected**: the gateway's own status port (15021) has no HTTP filter;
  the NetworkPolicy (`ingress-network-policies.md`) already closes it for pods.

```powershell
kubectl apply -k k8s
kubectl get authorizationpolicy -n istio-ingress
```

## L2. Check

Repeat the L0 loop. Expected:

```
/realms/itsm/.well-known/openid-configuration 200
/admin/master/console/ 403
/realms/master/.well-known/openid-configuration 403
//admin/master/console/ 403
```

Give istiod a few seconds to push the policy; a `200` right after the apply
isn't a failure yet.

**The body of a denied request:**

```powershell
curl.exe -sk https://keycloak.itsm.test/admin/master/console/
```

Expected: `RBAC: access denied`. The answer comes from the gateway, not from
Keycloak.

**Path tricks:**

```powershell
foreach ($p in '/realms/itsm/../master/.well-known/openid-configuration',
               '/Realms/itsm/.well-known/openid-configuration') {
  "$p " + (curl.exe -sk -m 5 --path-as-is -o NUL -w "%{http_code}" "https://keycloak.itsm.test$p")
}
```

- The first: `403`. Envoy removes the `..` segment before the policy is checked,
  so it sees `/realms/master/...`.
- The second: `403`. The path match is case-sensitive.

**The app:**

- `http://itsm.itsm.test` redirects to `https://` (port-80 rule).
- Login works: the login page with its CSS (`/resources/...`), the form post
  (`/realms/itsm/login-actions/...`), and the app's token call through the
  gateway (`/realms/itsm/protocol/openid-connect/token`).
- Ticket page, websocket, holiday lookup, logout.
- The account console: `https://keycloak.itsm.test/realms/itsm/account`.

## L3. What this means for the admin console

The Keycloak admin console is now closed from outside the cluster. That's
intended: the next topic (permanent Keycloak admin) reaches it through
`kubectl port-forward` to the Keycloak pod. That way doesn't go through the
gateway, and only someone with access to the cluster can use it.

Until then, if you need the admin console: remove the policy temporarily with
`kubectl delete authorizationpolicy itsm-gateway -n istio-ingress`; the next
`kubectl apply -k k8s` brings it back.

## Rebuild

Nothing new to install. The policy comes with `deploy.ps1`.

## Compose

Nothing changes: no gateway in Compose. The Keycloak admin console stays open
there (dev mode, local machine only).

## Next

- **Permanent Keycloak admin**: an admin account that survives a database
  reset, its password in the encrypted secrets, the admin console through
  `kubectl port-forward`.
- **Alternative to the policy**: the same allow-list as `HTTPRoute` matches
  (only `/realms/itsm` and `/resources` routed to Keycloak; everything else
  `404`). Routing and authorization would then be one thing; the policy keeps
  them apart and answers with an explicit `403`.
