package in.commart.keycloak.firebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads Firebase's token-signing certificates and keeps them until the max-age Google sends expires.
 * A kid we have not seen triggers one refresh, at most once a minute.
 */
public class GoogleKeySource implements FirebaseIdTokenVerifier.KeySource {

    public static final String DEFAULT_URL =
            "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern MAX_AGE = Pattern.compile("max-age=(\\d+)");
    private static final long MIN_REFRESH_MS = 60_000;
    private static final long DEFAULT_TTL_MS = 3_600_000;

    private final String url;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private Map<String, PublicKey> keys = Map.of();
    private long expiresAtMs = 0;
    private long lastFetchMs = 0;

    public GoogleKeySource(String url) {
        this.url = url == null || url.isBlank() ? DEFAULT_URL : url;
    }

    @Override
    public synchronized PublicKey keyFor(String kid) throws Exception {
        long now = System.currentTimeMillis();
        boolean stale = now >= expiresAtMs;
        boolean unknown = !keys.containsKey(kid);
        if ((stale || unknown) && now - lastFetchMs >= MIN_REFRESH_MS) {
            refresh(now);
        }
        return keys.get(kid);
    }

    private void refresh(long now) throws Exception {
        lastFetchMs = now;
        HttpResponse<String> res = http.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) throw new IllegalStateException("key endpoint returned " + res.statusCode());

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Map<String, PublicKey> parsed = new HashMap<>();
        JsonNode root = JSON.readTree(res.body());
        root.fields().forEachRemaining(e -> {
            try {
                X509Certificate cert = (X509Certificate) cf.generateCertificate(
                        new ByteArrayInputStream(e.getValue().asText().getBytes(StandardCharsets.US_ASCII)));
                parsed.put(e.getKey(), cert.getPublicKey());
            } catch (Exception ignored) {
                // skip an unparsable entry, keep the others
            }
        });
        if (parsed.isEmpty()) throw new IllegalStateException("no usable keys in response");

        long ttl = DEFAULT_TTL_MS;
        String cacheControl = res.headers().firstValue("Cache-Control").orElse("");
        Matcher m = MAX_AGE.matcher(cacheControl);
        if (m.find()) ttl = Long.parseLong(m.group(1)) * 1000;
        keys = Map.copyOf(parsed);
        expiresAtMs = now + ttl;
    }
}
