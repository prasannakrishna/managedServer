package in.commart.keycloak.firebase;

import in.commart.keycloak.firebase.FirebaseIdTokenVerifier.InvalidTokenException;
import in.commart.keycloak.firebase.FirebaseIdTokenVerifier.VerifiedPhone;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.authentication.AuthenticationFlowError;
import org.keycloak.authentication.Authenticator;
import org.keycloak.events.Errors;
import org.keycloak.models.AuthenticatorConfigModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.representations.idm.OAuth2ErrorRepresentation;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Direct-grant authenticator. The client sends the Firebase ID token it got after the user verified an SMS OTP
 * in the browser (form parameter "firebase_token"). We check the token, take the verified phone number from it,
 * and sign in the one enabled user whose "mobileNumber" attribute matches.
 */
public class FirebasePhoneAuthenticator implements Authenticator {

    private static final Logger LOG = Logger.getLogger(FirebasePhoneAuthenticator.class);

    static final String PARAM = "firebase_token";
    static final String MOBILE_ATTRIBUTE = "mobileNumber";

    private final GoogleKeySource keySource;

    public FirebasePhoneAuthenticator(GoogleKeySource keySource) {
        this.keySource = keySource;
    }

    @Override
    public void authenticate(AuthenticationFlowContext context) {
        String projectId = setting(context, FirebasePhoneAuthenticatorFactory.PROJECT_ID, "COMMART_FIREBASE_PROJECT_ID", "");
        String countryCode = setting(context, FirebasePhoneAuthenticatorFactory.COUNTRY_CODE, "COMMART_DEFAULT_COUNTRY_CODE", "+91");
        if (projectId.isBlank()) {
            LOG.error("Firebase project id is not configured (authenticator config 'projectId' or env COMMART_FIREBASE_PROJECT_ID)");
            fail(context, AuthenticationFlowError.INTERNAL_ERROR, 500, "server_error", "Phone sign-in is not configured");
            return;
        }

        MultivaluedMap<String, String> form = context.getHttpRequest().getDecodedFormParameters();
        String token = form.getFirst(PARAM);
        if (token == null || token.isBlank()) {
            context.getEvent().error(Errors.INVALID_USER_CREDENTIALS);
            fail(context, AuthenticationFlowError.INVALID_USER, 401, "invalid_grant", "Missing firebase_token");
            return;
        }

        VerifiedPhone verified;
        try {
            verified = new FirebaseIdTokenVerifier(projectId, keySource, Clock.systemUTC()).verify(token);
        } catch (InvalidTokenException e) {
            LOG.warnf("Firebase token rejected: %s", e.getMessage());
            context.getEvent().error(Errors.INVALID_USER_CREDENTIALS);
            fail(context, AuthenticationFlowError.INVALID_USER, 401, "invalid_grant", "Invalid firebase token");
            return;
        }

        KeycloakSession session = context.getSession();
        RealmModel realm = context.getRealm();
        Map<String, UserModel> matches = new LinkedHashMap<>();
        for (String variant : PhoneNumbers.variants(verified.phoneNumber(), countryCode)) {
            session.users().searchForUserByUserAttributeStream(realm, MOBILE_ATTRIBUTE, variant)
                    .forEach(u -> matches.putIfAbsent(u.getId(), u));
        }
        List<UserModel> users = List.copyOf(matches.values());

        if (users.isEmpty()) {
            // The caller proved ownership of this number, so telling them there is no account leaks nothing.
            context.getEvent().detail("firebase_uid", verified.uid()).error(Errors.USER_NOT_FOUND);
            fail(context, AuthenticationFlowError.UNKNOWN_USER, 401, "invalid_grant",
                    "No account is registered for this mobile number");
            return;
        }
        if (users.size() > 1) {
            LOG.errorf("%d users share the verified mobile number; refusing to sign in", users.size());
            context.getEvent().detail("firebase_uid", verified.uid()).error(Errors.INVALID_USER_CREDENTIALS);
            fail(context, AuthenticationFlowError.INVALID_USER, 401, "invalid_grant",
                    "More than one account uses this mobile number. Contact support.");
            return;
        }

        UserModel user = users.get(0);
        if (!user.isEnabled()) {
            context.getEvent().user(user).error(Errors.USER_DISABLED);
            fail(context, AuthenticationFlowError.USER_DISABLED, 401, "invalid_grant", "Account disabled");
            return;
        }

        context.getEvent().detail("firebase_uid", verified.uid());
        context.setUser(user);
        context.success();
    }

    private void fail(AuthenticationFlowContext context, AuthenticationFlowError error,
                      int status, String oauthError, String description) {
        context.failure(error, errorResponse(status, oauthError, description));
    }

    private static String setting(AuthenticationFlowContext context, String key, String env, String fallback) {
        AuthenticatorConfigModel cfg = context.getAuthenticatorConfig();
        String v = cfg == null || cfg.getConfig() == null ? null : cfg.getConfig().get(key);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    private static Response errorResponse(int status, String error, String description) {
        return Response.status(status)
                .entity(new OAuth2ErrorRepresentation(error, description))
                .type(MediaType.APPLICATION_JSON_TYPE)
                .build();
    }

    @Override
    public void action(AuthenticationFlowContext context) {
        // Direct grant has no follow-up form.
        context.failure(AuthenticationFlowError.INTERNAL_ERROR);
    }

    @Override
    public boolean requiresUser() {
        return false;
    }

    @Override
    public boolean configuredFor(KeycloakSession session, RealmModel realm, UserModel user) {
        return true;
    }

    @Override
    public void setRequiredActions(KeycloakSession session, RealmModel realm, UserModel user) {
        // none
    }

    @Override
    public void close() {
        // nothing to release
    }
}
