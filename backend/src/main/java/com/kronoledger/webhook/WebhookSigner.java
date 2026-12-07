package com.kronoledger.webhook;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Signs and verifies webhook payloads using timestamped HMAC-SHA256 with constant-time comparison. */
@Component
public class WebhookSigner {

    public static final String SIGNATURE_HEADER = "X-Krono-Signature";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    public String sign(String secret, long epochSeconds, String rawPayload) {
        String signedContent = epochSeconds + "." + rawPayload;
        String digestHex = hmacSha256Hex(secret, signedContent);
        return "t=" + epochSeconds + ",v1=" + digestHex;
    }

    public boolean verify(String secret, String rawPayload, String signatureHeader, long maxAgeSeconds) {
        if (secret == null || rawPayload == null || signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }

        Long timestamp = null;
        String providedSig = null;
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                try {
                    timestamp = Long.parseLong(trimmed.substring(2));
                } catch (NumberFormatException ignored) {
                    return false;
                }
            } else if (trimmed.startsWith("v1=")) {
                providedSig = trimmed.substring(3);
            }
        }

        if (timestamp == null || providedSig == null || providedSig.isBlank()) {
            return false;
        }

        long skew = Math.abs(Instant.now().getEpochSecond() - timestamp);
        if (maxAgeSeconds > 0 && skew > maxAgeSeconds) {
            return false;
        }

        String expectedSig = hmacSha256Hex(secret, timestamp + "." + rawPayload);
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                providedSig.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String hmacSha256Hex(String secret, String content) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }
}
