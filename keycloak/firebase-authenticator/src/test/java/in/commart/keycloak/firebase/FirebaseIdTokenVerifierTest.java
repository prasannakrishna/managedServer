package in.commart.keycloak.firebase;

import in.commart.keycloak.firebase.FirebaseIdTokenVerifier.InvalidTokenException;
import in.commart.keycloak.firebase.FirebaseIdTokenVerifier.VerifiedPhone;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FirebaseIdTokenVerifierTest {

    private static final String PROJECT = "commart-99e4b";
    private static final long NOW = 1_800_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);

    private static KeyPair good;
    private static KeyPair attacker;
    private static FirebaseIdTokenVerifier verifier;

    @BeforeAll
    static void setUp() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        good = gen.generateKeyPair();
        attacker = gen.generateKeyPair();
        PublicKey goodKey = good.getPublic();
        verifier = new FirebasePhoneAuthenticatorTestSupport().verifier(goodKey);
    }

    /** Test helper so the key source is a lambda over a single known kid. */
    static class FirebasePhoneAuthenticatorTestSupport {
        FirebaseIdTokenVerifier verifier(PublicKey key) {
            return new FirebaseIdTokenVerifier(PROJECT, kid -> "k1".equals(kid) ? key : null, CLOCK);
        }
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String sign(KeyPair signer, String alg, String kid, String claimsJson) throws Exception {
        String header = "{\"alg\":\"" + alg + "\",\"kid\":\"" + kid + "\",\"typ\":\"JWT\"}";
        String body = b64(header) + "." + b64(claimsJson);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(signer.getPrivate());
        sig.update(body.getBytes(StandardCharsets.US_ASCII));
        return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
    }

    private static String claims(String iss, String aud, long exp, long iat, String provider, String phone) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"iss\":\"").append(iss).append("\",\"aud\":\"").append(aud).append("\"");
        sb.append(",\"sub\":\"firebase-uid-1\",\"exp\":").append(exp).append(",\"iat\":").append(iat);
        sb.append(",\"auth_time\":").append(iat);
        if (phone != null) sb.append(",\"phone_number\":\"").append(phone).append("\"");
        sb.append(",\"firebase\":{\"sign_in_provider\":\"").append(provider).append("\"}}");
        return sb.toString();
    }

    private static String validClaims() {
        return claims("https://securetoken.google.com/" + PROJECT, PROJECT, NOW + 3600, NOW - 10, "phone", "+919876543210");
    }

    @Test
    void validPhoneToken_returnsUidAndPhone() throws Exception {
        VerifiedPhone v = verifier.verify(sign(good, "RS256", "k1", validClaims()));
        assertEquals("+919876543210", v.phoneNumber());
        assertEquals("firebase-uid-1", v.uid());
    }

    @Test
    void tokenSignedByAnotherKey_isRejected() throws Exception {
        InvalidTokenException e = assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(attacker, "RS256", "k1", validClaims())));
        assertEquals("bad signature", e.getMessage());
    }

    @Test
    void tamperedPayload_isRejected() throws Exception {
        String t = sign(good, "RS256", "k1", validClaims());
        String[] p = t.split("\\.");
        String forged = p[0] + "." + b64(validClaims().replace("+919876543210", "+911111111111")) + "." + p[2];
        assertThrows(InvalidTokenException.class, () -> verifier.verify(forged));
    }

    @Test
    void expiredToken_isRejected() throws Exception {
        String c = claims("https://securetoken.google.com/" + PROJECT, PROJECT, NOW - 1, NOW - 7200, "phone", "+919876543210");
        assertEquals("token expired", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "RS256", "k1", c))).getMessage());
    }

    @Test
    void tokenFromAnotherFirebaseProject_isRejected() throws Exception {
        String c = claims("https://securetoken.google.com/other-project", "other-project", NOW + 3600, NOW - 10, "phone", "+919876543210");
        assertThrows(InvalidTokenException.class, () -> verifier.verify(sign(good, "RS256", "k1", c)));
        String wrongAud = claims("https://securetoken.google.com/" + PROJECT, "other-project", NOW + 3600, NOW - 10, "phone", "+919876543210");
        assertEquals("wrong audience", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "RS256", "k1", wrongAud))).getMessage());
    }

    @Test
    void nonPhoneSignIn_isRejected() throws Exception {
        String c = claims("https://securetoken.google.com/" + PROJECT, PROJECT, NOW + 3600, NOW - 10, "google.com", "+919876543210");
        assertEquals("not a phone sign-in", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "RS256", "k1", c))).getMessage());
    }

    @Test
    void missingPhoneNumber_isRejected() throws Exception {
        String c = claims("https://securetoken.google.com/" + PROJECT, PROJECT, NOW + 3600, NOW - 10, "phone", null);
        assertEquals("token has no phone number", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "RS256", "k1", c))).getMessage());
    }

    @Test
    void tokenIssuedInTheFuture_isRejected() throws Exception {
        String c = claims("https://securetoken.google.com/" + PROJECT, PROJECT, NOW + 9000, NOW + 600, "phone", "+919876543210");
        assertEquals("token issued in the future", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "RS256", "k1", c))).getMessage());
    }

    @Test
    void unknownKeyId_algNoneAndGarbage_areRejected() throws Exception {
        assertEquals("unknown signing key", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "RS256", "nope", validClaims()))).getMessage());
        assertEquals("unexpected algorithm", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(b64("{\"alg\":\"none\",\"kid\":\"k1\"}") + "." + b64(validClaims()) + ".")).getMessage());
        assertEquals("unexpected algorithm", assertThrows(InvalidTokenException.class,
                () -> verifier.verify(sign(good, "HS256", "k1", validClaims()))).getMessage());
        assertThrows(InvalidTokenException.class, () -> verifier.verify("abc"));
        assertThrows(InvalidTokenException.class, () -> verifier.verify(""));
        assertThrows(InvalidTokenException.class, () -> verifier.verify(null));
    }

    @Test
    void phoneVariants_coverStoredFormats() {
        Set<String> v = PhoneNumbers.variants("+919876543210", "+91");
        assertTrue(v.containsAll(Set.of("+919876543210", "919876543210", "9876543210")));
        Set<String> other = PhoneNumbers.variants("+14155550123", "+91");
        assertEquals(Set.of("+14155550123", "14155550123"), other);
        assertTrue(PhoneNumbers.variants("", "+91").isEmpty());
    }
}
