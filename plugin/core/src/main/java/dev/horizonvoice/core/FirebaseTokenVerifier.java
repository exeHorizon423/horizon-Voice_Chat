package dev.horizonvoice.core;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies a Firebase Authentication ID token (a signed JWT) without any Firebase library,
 * following Google's documented checks: RS256 signature with Google's public certificate,
 * {@code aud} = project id, {@code iss} = securetoken.google.com/project id, not expired,
 * {@code sub} present.
 */
public final class FirebaseTokenVerifier implements TokenVerifier {
    /** Where the public keys come from; tests supply their own. */
    public interface KeyProvider {
        /** The public key for this key id, or null when unknown. */
        PublicKey key(String kid);
    }

    private static final long SKEW_SECONDS = 300;

    private final String projectId;
    private final KeyProvider keys;

    public FirebaseTokenVerifier(String projectId, KeyProvider keys) {
        this.projectId = projectId;
        this.keys = keys;
    }

    /** Verifier that downloads Google's keys. */
    public static FirebaseTokenVerifier google(String projectId) {
        return new FirebaseTokenVerifier(projectId, new GoogleKeys());
    }

    @Override
    public Identity verify(String token) throws InvalidTokenException {
        return verify(token, System.currentTimeMillis() / 1000);
    }

    Identity verify(String token, long nowSeconds) throws InvalidTokenException {
        if (token == null || token.length() > 8192) {
            throw new InvalidTokenException("no token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new InvalidTokenException("not a JWT");
        }
        Map<String, Object> header;
        Map<String, Object> payload;
        byte[] sig;
        try {
            Base64.Decoder dec = Base64.getUrlDecoder();
            header = Json.parseObject(new String(dec.decode(parts[0]), StandardCharsets.UTF_8));
            payload = Json.parseObject(new String(dec.decode(parts[1]), StandardCharsets.UTF_8));
            sig = dec.decode(parts[2]);
        } catch (Exception e) {
            throw new InvalidTokenException("unreadable token");
        }
        if (!"RS256".equals(Json.str(header, "alg"))) {
            throw new InvalidTokenException("wrong algorithm");
        }
        String kid = Json.str(header, "kid");
        PublicKey pub = kid == null ? null : keys.key(kid);
        if (pub == null) {
            throw new InvalidTokenException("unknown key");
        }
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(pub);
            s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!s.verify(sig)) {
                throw new InvalidTokenException("bad signature");
            }
        } catch (InvalidTokenException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidTokenException("bad signature");
        }
        if (!projectId.equals(Json.str(payload, "aud"))) {
            throw new InvalidTokenException("wrong project");
        }
        if (!("https://securetoken.google.com/" + projectId).equals(Json.str(payload, "iss"))) {
            throw new InvalidTokenException("wrong issuer");
        }
        Long exp = Json.num(payload, "exp");
        Long iat = Json.num(payload, "iat");
        if (exp == null || exp <= nowSeconds) {
            throw new InvalidTokenException("expired");
        }
        if (iat == null || iat > nowSeconds + SKEW_SECONDS) {
            throw new InvalidTokenException("issued in the future");
        }
        String sub = Json.str(payload, "sub");
        if (sub == null || sub.isEmpty() || sub.length() > 128) {
            throw new InvalidTokenException("no subject");
        }
        String email = Json.str(payload, "email");
        return new Identity(sub, email == null ? "" : email);
    }

    /** Google's public certificates, cached, refreshed when they expire or an unknown key shows up. */
    static final class GoogleKeys implements KeyProvider {
        private static final URI URL = URI.create(
                "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com");
        private static final Pattern MAX_AGE = Pattern.compile("max-age=(\\d+)");
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        private Map<String, PublicKey> cache = Map.of();
        private long expiresAt;
        private long lastTry;

        @Override
        public synchronized PublicKey key(String kid) {
            long now = System.currentTimeMillis();
            PublicKey k = cache.get(kid);
            if (k != null && now < expiresAt) {
                return k;
            }
            if (now - lastTry >= 60_000 || cache.isEmpty()) {
                refresh(now);
            }
            return cache.get(kid);
        }

        synchronized int keyCount() {
            return cache.size();
        }

        private void refresh(long now) {
            lastTry = now;
            try {
                HttpResponse<String> r = http.send(
                        HttpRequest.newBuilder(URL).timeout(Duration.ofSeconds(8)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 200) {
                    return;
                }
                Map<String, Object> certs = Json.parseObject(r.body());
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                Map<String, PublicKey> next = new HashMap<>();
                for (Map.Entry<String, Object> e : certs.entrySet()) {
                    if (e.getValue() instanceof String pem) {
                        X509Certificate c = (X509Certificate) cf.generateCertificate(
                                new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
                        next.put(e.getKey(), c.getPublicKey());
                    }
                }
                long ttl = 3600;
                Matcher m = MAX_AGE.matcher(r.headers().firstValue("cache-control").orElse(""));
                if (m.find()) {
                    ttl = Math.max(60, Math.min(Long.parseLong(m.group(1)), 86400));
                }
                if (!next.isEmpty()) {
                    cache = next;
                    expiresAt = now + ttl * 1000;
                }
            } catch (Exception ignored) {
                // keep the old keys; the next login tries again after a minute
            }
        }
    }
}
