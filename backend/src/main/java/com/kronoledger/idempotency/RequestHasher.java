package com.kronoledger.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Computes deterministic SHA-256 fingerprints over request payloads and key-sorted metadata maps. */
@Component
public class RequestHasher {

    private final ObjectMapper objectMapper;

    public RequestHasher(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public String hashCanonical(Object payload, Map<String, String> optionalMetadata) {
        Map<String, String> sortedMeta = (optionalMetadata == null || optionalMetadata.isEmpty())
                ? Map.of()
                : new TreeMap<>(optionalMetadata);
        String canonical = objectMapper.writeValueAsString(payload) + "|" + objectMapper.writeValueAsString(sortedMeta);
        return sha256Hex(canonical);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
