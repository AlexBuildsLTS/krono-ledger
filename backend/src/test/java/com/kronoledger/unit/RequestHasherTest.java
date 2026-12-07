package com.kronoledger.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.kronoledger.idempotency.RequestHasher;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RequestHasherTest {

    private final RequestHasher hasher = new RequestHasher(new ObjectMapper());

    @Test
    void producesIdenticalHashRegardlessOfMetadataKeyOrder() {
        Map<String, String> metaA = new LinkedHashMap<>();
        metaA.put("orderId", "ORD-1");
        metaA.put("channel", "web");

        Map<String, String> metaB = new LinkedHashMap<>();
        metaB.put("channel", "web");
        metaB.put("orderId", "ORD-1");

        String hash1 = hasher.hashCanonical(Map.of("amount", 1000), metaA);
        String hash2 = hasher.hashCanonical(Map.of("amount", 1000), metaB);
        String hash3 = hasher.hashCanonical(Map.of("amount", 2000), metaA);

        assertThat(hash1).hasSize(64).isEqualTo(hash2);
        assertThat(hash1).isNotEqualTo(hash3);
    }
}
