#!/usr/bin/env python3
"""Create the `commart` (customer / B2C) realm on a Keycloak server. Idempotent: skips if the realm exists.

Usage (local dev):
  python3 create-commart-realm.py
Env overrides: KC_URL, KC_ADMIN, KC_ADMIN_PASSWORD, FIREBASE_PROJECT_ID, COMMART_REDIRECT_URIS (comma separated), COMMART_WEB_ORIGINS
"""
import json, os, sys, urllib.request, urllib.parse, urllib.error

KC = os.environ.get("KC_URL", "http://localhost:8181")
ADMIN = os.environ.get("KC_ADMIN", "admin")
ADMIN_PW = os.environ.get("KC_ADMIN_PASSWORD", "admin123")
REDIRECTS = os.environ.get("COMMART_REDIRECT_URIS", "http://localhost:5173/*,http://127.0.0.1:5173/*").split(",")
ORIGINS = os.environ.get("COMMART_WEB_ORIGINS", "http://localhost:5173,http://127.0.0.1:5173").split(",")
API_AUDIENCE = "commart-api"


def call(method, path, token=None, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(KC + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def admin_token():
    form = urllib.parse.urlencode({"client_id": "admin-cli", "username": ADMIN, "password": ADMIN_PW,
                                   "grant_type": "password"}).encode()
    with urllib.request.urlopen(urllib.request.Request(KC + "/realms/master/protocol/openid-connect/token", data=form)) as r:
        return json.load(r)["access_token"]


def mapper(name, mtype, config):
    return {"name": name, "protocol": "openid-connect", "protocolMapper": mtype, "config": config}


def customer_mappers():
    return [
        mapper("userType", "oidc-hardcoded-claim-mapper",
               {"claim.name": "userType", "claim.value": "CUSTOMER", "jsonType.label": "String",
                "access.token.claim": "true", "id.token.claim": "true", "userinfo.token.claim": "true"}),
        mapper("api-audience", "oidc-audience-mapper",
               {"included.custom.audience": API_AUDIENCE, "access.token.claim": "true", "id.token.claim": "false"}),
        mapper("mobileNumber", "oidc-usermodel-attribute-mapper",
               {"user.attribute": "mobileNumber", "claim.name": "mobileNumber", "jsonType.label": "String",
                "access.token.claim": "true", "id.token.claim": "true", "userinfo.token.claim": "true"}),
        # Existing customers keep their old customers.id here; new ones fall back to the Keycloak "sub".
        mapper("customerId", "oidc-usermodel-attribute-mapper",
               {"user.attribute": "customerId", "claim.name": "customerId", "jsonType.label": "String",
                "access.token.claim": "true", "id.token.claim": "false", "userinfo.token.claim": "false"}),
    ]


realm = {
    "realm": "commart",
    "displayName": "Commart",
    "enabled": True,
    "sslRequired": "external",          # use "all" in production
    "registrationAllowed": True,
    "registrationEmailAsUsername": False,
    "loginWithEmailAllowed": True,
    "duplicateEmailsAllowed": False,
    "resetPasswordAllowed": True,        # needs SMTP configured to actually send mail
    "verifyEmail": False,                # turn on once SMTP is configured
    "rememberMe": True,
    "bruteForceProtected": True,
    "failureFactor": 5,
    "maxFailureWaitSeconds": 900,
    "accessTokenLifespan": 300,          # 5 min
    "ssoSessionIdleTimeout": 604800,     # 7 days (matches old customer refresh token)
    "ssoSessionMaxLifespan": 2592000,    # 30 days
    "passwordPolicy": "length(8)",
    "clients": [{
        "clientId": "commart-customer-app",
        "name": "Commart customer web app",
        "enabled": True,
        "publicClient": True,
        "standardFlowEnabled": True,
        "directAccessGrantsEnabled": False,
        "implicitFlowEnabled": False,
        "serviceAccountsEnabled": False,
        "redirectUris": REDIRECTS,
        "webOrigins": ORIGINS,
        "attributes": {"pkce.code.challenge.method": "S256", "post.logout.redirect.uris": "+"},
        "protocolMappers": customer_mappers(),
    }],
}


def user_profile(current):
    attrs = [a for a in current["attributes"] if a["name"] not in ("mobileNumber", "customerId")]
    attrs.append({"name": "customerId", "displayName": "Customer id",
                  "permissions": {"view": ["admin"], "edit": ["admin"]}, "multivalued": False})
    attrs.append({
        "name": "mobileNumber",
        "displayName": "Mobile number",
        "validations": {"pattern": {"pattern": "^\\+?[0-9]{10,15}$",
                                    "error-message": "Enter a valid mobile number"}},
        "required": {"roles": ["user"]},
        "permissions": {"view": ["admin", "user"], "edit": ["admin", "user"]},
        "multivalued": False,
    })
    current["attributes"] = attrs
    return current


FLOW_ALIAS = "commart firebase direct grant"
PROVIDER_ID = "commart-firebase-phone-direct-grant"
OTP_CLIENT = "commart-customer-otp"
FIREBASE_PROJECT = os.environ.get("FIREBASE_PROJECT_ID", "commart-99e4b")


def ensure_mappers(token, client_uuid, wanted):
    status, current = call("GET", f"/admin/realms/commart/clients/{client_uuid}/protocol-mappers/models", token)
    have = {m["name"] for m in current}
    for m in wanted:
        if m["name"] not in have:
            st, body = call("POST", f"/admin/realms/commart/clients/{client_uuid}/protocol-mappers/models", token, m)
            print(f"  mapper {m['name']}: {'added' if st == 201 else f'FAILED {st} {body}'}")


def client_uuid(token, client_id):
    _, found = call("GET", f"/admin/realms/commart/clients?clientId={client_id}", token)
    return found[0]["id"] if found else None


def ensure_otp_flow(token):
    """Phone sign-in with a Firebase ID token. Needs the firebase-authenticator jar installed in Keycloak."""
    _, providers = call("GET", "/admin/realms/commart/authentication/authenticator-providers", token)
    if PROVIDER_ID not in [p["id"] for p in providers]:
        print("OTP: authenticator provider not installed in Keycloak - skipping phone sign-in flow")
        return
    _, flows = call("GET", "/admin/realms/commart/authentication/flows", token)
    flow = next((f for f in flows if f["alias"] == FLOW_ALIAS), None)
    if not flow:
        st, body = call("POST", "/admin/realms/commart/authentication/flows", token,
                        {"alias": FLOW_ALIAS, "description": "Sign in with a Firebase phone-auth ID token",
                         "providerId": "basic-flow", "topLevel": True, "builtIn": False})
        if st != 201:
            sys.exit(f"flow create failed: {st} {body}")
        alias_path = urllib.parse.quote(FLOW_ALIAS)
        st, body = call("POST", f"/admin/realms/commart/authentication/flows/{alias_path}/executions/execution",
                        token, {"provider": PROVIDER_ID})
        if st != 201:
            sys.exit(f"add execution failed: {st} {body}")
        _, execs = call("GET", f"/admin/realms/commart/authentication/flows/{alias_path}/executions", token)
        ex = execs[0]
        ex["requirement"] = "REQUIRED"
        st, body = call("PUT", f"/admin/realms/commart/authentication/flows/{alias_path}/executions", token, ex)
        if st not in (200, 202, 204):
            sys.exit(f"set requirement failed: {st} {body}")
        st, body = call("POST", f"/admin/realms/commart/authentication/executions/{ex['id']}/config", token,
                        {"alias": "firebase-phone-config",
                         "config": {"projectId": FIREBASE_PROJECT, "defaultCountryCode": "+91"}})
        if st != 201:
            sys.exit(f"flow config failed: {st} {body}")
        _, flows = call("GET", "/admin/realms/commart/authentication/flows", token)
        flow = next(f for f in flows if f["alias"] == FLOW_ALIAS)
        print("OTP: authentication flow created")
    if not client_uuid(token, OTP_CLIENT):
        st, body = call("POST", "/admin/realms/commart/clients", token, {
            "clientId": OTP_CLIENT, "name": "Commart customer phone sign-in", "enabled": True,
            "publicClient": True, "standardFlowEnabled": False, "implicitFlowEnabled": False,
            "directAccessGrantsEnabled": True, "serviceAccountsEnabled": False,
            "authenticationFlowBindingOverrides": {"direct_grant": flow["id"]},
            "protocolMappers": customer_mappers()})
        if st != 201:
            sys.exit(f"otp client create failed: {st} {body}")
        print(f"OTP: client '{OTP_CLIENT}' created")


SERVICE_CLIENT = "commart-customer-service"
SERVICE_ROLES = ("manage-users", "view-users", "query-users")


def ensure_service_client(token):
    """Confidential client for customerService: creates/updates customers in this realm and nothing else.
    Its secret is shown in the admin console (Clients > commart-customer-service > Credentials)."""
    if not client_uuid(token, SERVICE_CLIENT):
        st, body = call("POST", "/admin/realms/commart/clients", token, {
            "clientId": SERVICE_CLIENT, "name": "Commart customerService (user sync)", "enabled": True,
            "publicClient": False, "serviceAccountsEnabled": True, "standardFlowEnabled": False,
            "implicitFlowEnabled": False, "directAccessGrantsEnabled": False})
        if st != 201:
            sys.exit(f"service client create failed: {st} {body}")
        print(f"service: client '{SERVICE_CLIENT}' created")
    uuid = client_uuid(token, SERVICE_CLIENT)
    st, sa_user = call("GET", f"/admin/realms/commart/clients/{uuid}/service-account-user", token)
    mgmt = client_uuid(token, "realm-management")
    st, roles = call("GET", f"/admin/realms/commart/clients/{mgmt}/roles", token)
    wanted = [r for r in roles if r["name"] in SERVICE_ROLES]
    if len(wanted) != len(SERVICE_ROLES):
        sys.exit("realm-management roles not found")
    st, body = call("POST", f"/admin/realms/commart/users/{sa_user['id']}/role-mappings/clients/{mgmt}", token, wanted)
    if st not in (200, 204):
        sys.exit(f"service role mapping failed: {st} {body}")
    print(f"service: roles {', '.join(SERVICE_ROLES)} granted to the service account")


def main():
    token = admin_token()
    status, _ = call("GET", "/admin/realms/commart", token)
    if status == 200:
        print("realm 'commart' already exists - nothing to do")
    else:
        status, body = call("POST", "/admin/realms", token, realm)
        if status != 201:
            sys.exit(f"realm create failed: {status} {body}")
        print("realm 'commart' created")
    status, current = call("GET", "/admin/realms/commart/users/profile", token)
    if status != 200:
        sys.exit(f"cannot read user profile: {status} {current}")
    status, body = call("PUT", "/admin/realms/commart/users/profile", token, user_profile(current))
    if status not in (200, 204):
        sys.exit(f"user profile update failed: {status} {body}")
    print("user profile: mobileNumber, customerId attributes set")
    app_uuid = client_uuid(token, "commart-customer-app")
    if app_uuid:
        ensure_mappers(token, app_uuid, customer_mappers())
    ensure_otp_flow(token)
    ensure_service_client(token)


if __name__ == "__main__":
    main()
