# Customer realm `commart` (marketplace customers)

Separate from `scm` (organisation users). Customers sign in two ways and get the same kind of Keycloak token.

| Method | Client | How |
|---|---|---|
| Username + password | `commart-customer-app` | Authorization Code + PKCE (browser redirect to Keycloak). Password grant is disabled on this client. |
| Mobile OTP | `commart-customer-otp` | The app verifies the SMS OTP with Firebase in the browser, then posts the Firebase ID token to Keycloak's token endpoint: `grant_type=password&client_id=commart-customer-otp&firebase_token=<id token>`. A custom authenticator verifies the token and signs in the user whose `mobileNumber` attribute matches. Password sign-in on this client is refused. |

Token claims (both clients): `sub`, `userType=CUSTOMER`, `aud` contains `commart-api`, `mobileNumber`, and `customerId` when the user has that attribute.
Existing customers get a `customerId` user attribute holding their old `customers.id`. Services use the `customerId` claim and fall back to `sub`.

## Files in this folder

- `commart-realm.template.json`: realm import. Placeholders `${COMMART_REDIRECT_URI}`, `${COMMART_WEB_ORIGIN}` and `${COMMART_CUSTOMER_SERVICE_SECRET}`; `sslRequired=all`. Includes the `commart-customer-service` service account and its three roles. Tested by importing it into a fresh Keycloak and signing in by phone.
- `create-commart-realm.py`: builds the same realm through the admin API (local dev). Safe to run again.
- `firebase-authenticator/`: Maven project for the authenticator extension. `mvn package` runs 10 unit tests.

## Deploy the extension

1. `cd firebase-authenticator && mvn package` produces `target/commart-firebase-phone-authenticator.jar`.
2. Put the jar in Keycloak's `providers/` folder. With the official image:

```dockerfile
FROM quay.io/keycloak/keycloak:26.5.2 AS build
COPY commart-firebase-phone-authenticator.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build
FROM quay.io/keycloak/keycloak:26.5.2
COPY --from=build /opt/keycloak/ /opt/keycloak/
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
```

3. Import `commart-realm.template.json` with `--import-realm`, the same way as the `scm` realm, with the two placeholders set as environment variables.
4. The Firebase project id is stored in the flow's authenticator config (`projectId`, default `commart-99e4b`). Keycloak must be able to reach `https://www.googleapis.com` to fetch Google's signing keys. They are cached for the max-age Google sends.

## Caveats

- Keycloak logs `KC-SERVICES0047 ... implementing the internal SPI authenticator`. The authenticator SPI is internal and may change between Keycloak versions. Re-run the extension tests and a phone sign-in after every Keycloak upgrade.
- Firebase pricing (Google Identity Platform page): the first 10 SMS per day are free, and India costs about $0.07 per SMS after that. Configure reCAPTCHA and the SMS region allow list in the Firebase console to limit abuse.
- Keycloak cannot enforce a unique `mobileNumber`. The authenticator refuses to sign in when two users share a number. Enforce uniqueness at registration.
- Direct-grant sign-in does not go through Keycloak's brute-force detector. Guessing is limited by Firebase's own OTP limits.
- `verifyEmail` and forgot-password need SMTP configured in the realm.

## Cart and order services: token check rollout

`CustomerTokenFilter` protects customer-owned routes and is controlled by `commart.auth.mode`:

- Order service: `GET /api/v1/orders/customer/{id}`. The customer app calls this service directly, so it can be enforced once the app signs in through Keycloak.
- Cart service (`/api/carts`, `/api/subscription-cart`, `/api/community-carts/.../customer/{id}`): **keep this in `shadow` or `off` for now.** The browser does not call the cart service. It calls `customerService /api/cart/...`, and customerService then calls the cart service server to server without the customer's token. In `enforce` mode those internal calls would be rejected with 401.

Rollout:

1. `shadow` (default): validates tokens and logs `[auth-shadow] would reject ...`, never blocks. Legacy customerService tokens show up in those logs.
2. Order service: once the customer app signs in through Keycloak and the shadow log is clean, set `commart.auth.mode=enforce` (or the environment variable `COMMART_AUTH_MODE=enforce`).
3. Cart: customerService now checks `/api/cart/**` and forwards the customer's token to the cart service (see the customerService section). Enforce on customerService first, then on the cart service.
4. Other settings: `commart.auth.issuer-uri` (default `http://localhost:8181/realms/commart`, in production the public `https://auth.<domain>/realms/commart`), `commart.auth.jwk-set-uri` (optional internal URL), `commart.auth.audience` (default `commart-api`).

Not covered yet: order-by-id routes on the order service, `/api/v1/subscriptions` on the cart service, and the payment, shipment and notification services.

## customerService

### Token check
`security/CustomerTokenFilter` checks the Keycloak customer token on the customer-facing routes. It uses the same `commart.auth.*` properties and modes as the cart and order services (default `shadow`).

| Where the customer id is | Routes |
|---|---|
| Path `{customerId}` | `/api/profile/{id}` and its address routes, `/api/cart/{id}`, `/api/cart/{id}/eligibility`, `/api/cart/checkout/{id}`, `/api/cart/subscription/{id}`, `/api/cart/subscription/checkout/{id}` |
| Query `customerId=` | `GET /api/orders`, `/api/notifications` (list, read-all, delete), `GET /api/payments/methods`, `GET /api/subscriptions/products`, `GET /api/products/for-me` |
| JSON body `customerId` | `POST /api/cart/add`, `/api/cart/subscription/add`, `/api/orders`, `/api/payments/process`, `/api/payments/methods`, `/api/subscriptions/products` |
| Token only (ownership not checked yet) | order by id, subscription hold/resume/cancel/confirm by id, notification read by id, shipments |

Not covered on purpose: `/api/users/**` (login, register, OTP, reset, verify), product browsing, `/api/subscriptions/plans`.
**Open and unprotected: `/api/v1/customers/**`** lists, creates, updates and deletes any customer. It looks like an internal API. Lock it to staff or service callers before production.

In shadow mode the legacy app produces `[auth-shadow] would reject ... missing bearer token` lines for every customer call. That is expected until the app runs in `keycloak` mode.

### Cart token forwarding
`CartServiceClient` now forwards the customer's `Authorization` header to the cart service (only when there is an incoming request with that header). After the app signs in through Keycloak, the cart service can move to `enforce`.

### Keycloak user sync
`keycloak/KeycloakCustomerSync` mirrors customers into the realm:

| Event | Keycloak change |
|---|---|
| Register (`POST /api/users/create`) | Creates the user with the same password, `customerId` = `customers.id`, `mobileNumber`, email and name. If Keycloak refuses (for example the password policy, minimum 8 characters), the registration fails with Keycloak's message and the database insert is rolled back. If the database transaction rolls back after the user was created, the Keycloak user is deleted again. |
| Password reset | Sets the new password. |
| Profile PATCH of name, email or mobile | Updates the user (phone sign-in matches on `mobileNumber`). |

Customers not yet in Keycloak (not migrated) are skipped for reset and profile changes, never failed.

Settings (sync is off by default):

| Property | Default |
|---|---|
| `commart.keycloak.sync.enabled` | `false` |
| `commart.keycloak.base-url` | `http://localhost:8181` |
| `commart.keycloak.realm` | `commart` |
| `commart.keycloak.client-id` | `commart-customer-service` |
| `commart.keycloak.client-secret` | empty. Set it through the environment variable `COMMART_KEYCLOAK_CLIENT_SECRET`, never in the config repo. |

The client `commart-customer-service` is confidential, has only a service account, and holds only `manage-users`, `view-users` and `query-users` in this realm (not the master admin). Locally its secret is in the admin console under Clients > commart-customer-service > Credentials. In the production template it is `${COMMART_CUSTOMER_SERVICE_SECRET}`.

Turn sync on before the app switches to `keycloak` mode, otherwise new sign-ups cannot sign in.

### Tests
- `mvn test` runs `CustomerTokenFilterTest` (14), `KeycloakCustomerSyncTest` (14, mocked Keycloak) and `CartServiceClientForwardingTest` (5).
- `KeycloakCustomerSyncIT` runs against a real Keycloak when `KC_IT_SECRET` is set (optional `KC_IT_URL`, `KC_IT_ADMIN_USER`, `KC_IT_ADMIN_PASSWORD`). Otherwise it is skipped.

## Customer app (`scm-customer-app`)

Controlled by `VITE_AUTH_MODE` at build time. The default is `legacy`, which keeps signing in through customerService exactly as before.

| Variable | Meaning |
|---|---|
| `VITE_AUTH_MODE=keycloak` | Turn on Keycloak sign-in. |
| `VITE_KEYCLOAK_URL` | Keycloak base URL (falls back to `VITE_AUTH_BASE`, then `http://localhost:8181`). Required in production builds. |
| `VITE_KEYCLOAK_REALM` | Defaults to `commart`. |

In `keycloak` mode:
- The Sign In tab sends the user to Keycloak's login page (PKCE) and back. Passwords are never typed into the app.
- The mobile-OTP tab still uses Firebase in the browser, then posts the Firebase ID token to Keycloak (`commart-customer-otp`).
- Tokens are refreshed before they expire and after a 401. A page reload restores the session.
- `src/services/keycloakAuth.js` holds all of this. `npm run test:unit` runs its 17 tests.
- Calls to customerService (cart, subscriptions, profile) now send the bearer token through `authFetch`. The order, payment, shipment and notification services already read `accessToken` from `localStorage`, which this code keeps filled.

Before turning `keycloak` mode on in production:
1. **New sign-ups:** done in customerService. Turn on `commart.keycloak.sync.enabled` with the client secret first.
2. **Existing customers are not in Keycloak yet.** They need a one-time migration (username, email, name, `mobileNumber`, `customerId`). Their bcrypt passwords cannot be imported, so password users reset their password (needs SMTP) while OTP users can sign in right away.
3. Add the production app URL to the client's redirect URIs and web origins. For the Capacitor mobile builds also add the app origins (`http://localhost/*` on Android, `capacitor://localhost/*` on iOS). The mobile redirect has not been tested on a device.
4. The access and refresh tokens live in `localStorage` (as before). Keep the app free of third-party scripts and untrusted HTML.
