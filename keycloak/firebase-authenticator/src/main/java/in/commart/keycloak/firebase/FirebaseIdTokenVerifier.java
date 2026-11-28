package in.commart.keycloak.firebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.util.Base64;

/**
 * Verifies a Firebase Authentication ID token (RS256) the way Google documents it:
 * https://firebase.google.com/docs/auth/admin/verify-id-tokens#verify_id_tokens_using_a_third-party_jwt_library
 *
 * Pure Java, no Keycloak classes, so it can be unit tested on its own.
 * Only phone sign-ins are accepted (firebase.sign_in_provider == "phone").
 */
public final class FirebaseIdTokenVerifier {

    /** Source of Google's signing keys, looked up by the "kid" header of the token. */
    public interface KeySource {
        PublicKey keyFor(String kid) throws Exception;
    }

    public record VerifiedPhone(String uid, String phoneNumber) { }

    public static class InvalidTokenException extends Exception {
        public InvalidTokenException(String message) { super(message); }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CLOCK_SKEW_SECONDS = 60;

    private final String projectId;
    private final KeySource keys;
    private final Clock clock;

    public FirebaseIdTokenVerifier(String projectId, KeySource keys, Clock clock) {
        if (projectId == null || projectId.isBlank()) throw new IllegalArgumentException("projectId is required");
        this.projectId = projectId;
        this.keys = keys;
        this.clock = clock;
    }

    public VerifiedPhone verify(String idToken) throws InvalidTokenException {
        if (idToken == null || idToken.isBlank()) throw new InvalidTokenException("token is empty");
        String[] parts = idToken.trim().split("\\.", -1);
        if (parts.length != 3) throw new InvalidTokenException("token is not a JWT");

        JsonNode header;
        JsonNode claims;
        byte[] signature;
        try {
            Base64.Decoder dec = Base64.getUrlDecoder();
            header = JSON.readTree(dec.decode(parts[0]));
            claims = JSON.readTree(dec.decode(parts[1]));
            signature = dec.decode(parts[2]);
        } catch (Exception e) {
            throw new InvalidTokenException("token is malformed");
        }

        if (!"RS256".equals(text(header, "alg"))) throw new InvalidTokenException("unexpected algorithm");
        String kid = text(header, "kid");
        if (kid == null) throw new InvalidTokenException("token has no key id");

        PublicKey key;
        try {
            key = keys.keyFor(kid);
        } catch (Exception e) {
            throw new InvalidTokenException("cannot load signing keys");
        }
        if (key == null) throw new InvalidTokenException("unknown signing key");

        try {
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initVerify(key);
            sig.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!sig.verify(signature)) throw new InvalidTokenException("bad signature");
        } catch (InvalidTokenException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidTokenException("bad signature");
        }

        long now = clock.instant().getEpochSecond();
        if (!("https://securetoken.google.com/" + projectId).equals(text(claims, "iss")))
            throw new InvalidTokenException("wrong issuer");
        if (!projectId.equals(text(claims, "aud"))) throw new InvalidTokenException("wrong audience");
        if (!claims.has("exp") || claims.get("exp").asLong() <= now) throw new InvalidTokenException("token expired");
        if (!claims.has("iat") || claims.get("iat").asLong() > now + CLOCK_SKEW_SECONDS)
            throw new InvalidTokenException("token issued in the future");
        if (claims.has("auth_time") && claims.get("auth_time").asLong() > now + CLOCK_SKEW_SECONDS)
            throw new InvalidTokenException("auth_time in the future");

        String uid = text(claims, "sub");
        if (uid == null || uid.length() > 128) throw new InvalidTokenException("bad subject");

        String provider = text(claims.path("firebase"), "sign_in_provider");
        if (!"phone".equals(provider)) throw new InvalidTokenException("not a phone sign-in");

        String phone = text(claims, "phone_number");
        if (phone == null) throw new InvalidTokenException("token has no phone number");
        return new VerifiedPhone(uid, phone);
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return (v == null || v.isNull() || !v.isTextual() || v.asText().isBlank()) ? null : v.asText();
    }
}
