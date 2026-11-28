# Keycloak (realm `scm`) – fresh environment and production runbook

Files in this folder:

| File | Purpose |
|---|---|
| `scm-realm.json` | Raw export of the current dev realm. Reference only. Client secret is masked. |
| `scm-realm.template.json` | Import template. No users, no groups, placeholders for secrets and URLs, `sslRequired=all`, brute-force protection on. |

Tested on 26 Nov 2026: the template imported into a throwaway Keycloak 26.5.2 and gave the client, the 5 mappers
(`tenantId`, `orgId`, `domainType`, `roleType`, `subscriptionType`), the user-profile attributes, the roles
`ADMIN_ROLE` / `ASSOCIATE_ROLE`, and the client secret taken from the environment. The old dev secret was rejected.

## What is NOT in the realm file (and why)

- **Users and passwords.** Postgres (userService) is the source of truth. authService creates the Keycloak user on first
  login (401 -> provision) and userService creates it on user creation. Do not migrate dev users to prod.
- **Org / division groups.** userService creates them when an org or division is onboarded.
- **Signing keys.** Each Keycloak generates its own. Tokens from dev will not validate in prod. This is expected.

## 1. Prerequisites

1. A DNS name with a TLS certificate, for example `auth.<your-domain>`.
2. A dedicated Postgres database and user for Keycloak (do not reuse the dev database or the `prasannakrishnabhagwat` user).
3. Secrets generated and stored in your secret manager, not in the config repo:
   - `SCM_BACKEND_SECRET` (new random value, at least 32 characters)
   - `KC_DB_PASSWORD`
   - `KC_BOOTSTRAP_ADMIN_PASSWORD` (temporary admin, delete it after step 4)

## 2. Start Keycloak in production mode

Use the official image `quay.io/keycloak/keycloak:26.5.2`. Do not use `start-dev`.

```bash
docker run -d --name keycloak -p 8443:8443 -p 9000:9000 \
  -e KC_DB=postgres -e KC_DB_URL=jdbc:postgresql://<db-host>:5432/keycloak \
  -e KC_DB_USERNAME=keycloak -e KC_DB_PASSWORD="$KC_DB_PASSWORD" \
  -e KC_HOSTNAME=https://auth.<your-domain> \
  -e KC_HEALTH_ENABLED=true -e KC_METRICS_ENABLED=true \
  -e KC_HTTPS_CERTIFICATE_FILE=/certs/tls.crt -e KC_HTTPS_CERTIFICATE_KEY_FILE=/certs/tls.key \
  -e KC_BOOTSTRAP_ADMIN_USERNAME=tmpadmin -e KC_BOOTSTRAP_ADMIN_PASSWORD="$KC_BOOTSTRAP_ADMIN_PASSWORD" \
  -e SCM_BACKEND_SECRET -e SCM_REDIRECT_URI='https://<app-domain>/*' -e SCM_WEB_ORIGIN='https://<app-domain>' \
  -v /path/to/certs:/certs:ro \
  -v $PWD/scm-realm.template.json:/opt/keycloak/data/import/scm-realm.json:ro \
  quay.io/keycloak/keycloak:26.5.2 start --import-realm
```

Notes:
- If a load balancer or ingress terminates TLS, drop the certificate settings and use
  `-e KC_HTTP_ENABLED=true -e KC_PROXY_HEADERS=xforwarded` (only when Keycloak is reachable solely through that proxy).
- `--import-realm` skips a realm that already exists, so restarts do not overwrite later changes.
- Health: `https://<host>:9000/health/ready` (management port, keep it off the public internet).
- Do not expose `/admin` and the `master` realm publicly. Restrict them by network rule or ingress path.

## 3. Point the services at the new Keycloak

Change these in the `configuration` repo prod files (`authService-prod.yml`, `userService-prod.yml`):

| Setting | Current prod value | Needed |
|---|---|---|
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | `http://keycloak:8080/realms/scm` | `https://auth.<your-domain>/realms/scm` (must equal the `iss` claim in the tokens) |
| `...jwt.jwk-set-uri` | `http://keycloak:8080/...` | keep the internal URL here if you want, issuer stays public |
| `keycloak.server-url` | `http://keycloak:8080` | internal URL is fine for admin and token calls |
| `keycloak.client-secret` (authService) | in git | value of `SCM_BACKEND_SECRET`, from env or secret manager |
| `keycloak.admin.password` (userService) | in git | see "Hardening" below |

Why the issuer matters: Keycloak puts its public hostname in the `iss` claim. If services validate against an internal
`http://keycloak:8080/...` issuer while tokens say `https://auth.<your-domain>/...`, every request is rejected.

## 4. Verify, then remove the temporary admin

```bash
# 1. realm is up
curl -s https://auth.<your-domain>/realms/scm | head -c 200
# 2. client secret works
curl -s -X POST https://auth.<your-domain>/realms/scm/protocol/openid-connect/token \
  -d grant_type=client_credentials -d client_id=scm-backend -d client_secret="$SCM_BACKEND_SECRET"
# 3. end to end: create an org + user through userService, then log in through authService
#    and decode the access token. Expect tenantId, orgId, domainType, roleType, subscriptionType.
```

Then create a permanent admin in the `master` realm, log in as it, and delete `tmpadmin`.

## 5. Hardening to do before real traffic

1. **userService uses the master admin account** (`admin` / password in config). Replace it with a service-account client in
   realm `scm` that has only the `realm-management` roles it needs (`manage-users`, `view-users`, `query-users`,
   `manage-groups`/`query-groups`). This needs a small change in `KeycloakAdminConfig` (client_credentials instead of password).
2. authService also falls back to the master admin (`keycloak.admin.*`, default `admin/admin123`) to auto-provision users. Same fix.
3. Remove the log line in `KeycloakSyncService.syncUser` that prints the raw password.
4. Rotate every credential that currently lives in the config repo (client secret, `admin123`, DB passwords) and move them out of git.
5. Dev realm values to avoid in prod: redirect URI `*`, `sslRequired=external`, password grant for browser apps.

## 6. Keep the setup reproducible

- Re-export after any change made in the admin console:
  `POST /admin/realms/scm/partial-export?exportClients=true&exportGroupsAndRoles=true`, then re-create the template
  (strip users and groups, restore the `${...}` placeholders). Commit it.
- Back up the Keycloak database on a schedule. The dev database was lost once.
- Known limitation: the subscription claim is a stored user attribute, so expiry and per-division plans are not reflected
  in tokens. See the earlier analysis. A computed claim would fix this and does not change the realm file layout.

---

Customer realm (`commart`), phone sign-in extension and the cart/order token-check rollout are documented in COMMART-CUSTOMER-REALM.md.
