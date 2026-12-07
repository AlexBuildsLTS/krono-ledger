package com.kronoledger.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.kronoledger.webhook.WebhookSigner;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class WebhookSignerTest {

    private final WebhookSigner signer = new WebhookSigner();

    @Test
    void signsAndVerifiesValidHmacSha256Signature() {
        String secret = "whsec_test_secret_key_123456";
        String body = "{\"eventType\":\"transfer.completed\",\"amountMinor\":5000}";
        long now = Instant.now().getEpochSecond();

        String header = signer.sign(secret, now, body);

        assertThat(header).startsWith("t=" + now + ",v1=");
        assertThat(signer.verify(secret, body, header, 300)).isTrue();
        assertThat(signer.verify(secret, body + "tampered", header, 300)).isFalse();
        assertThat(signer.verify("wrong_secret", body, header, 300)).isFalse();
    }

    @Test
    void rejectsExpiredReplayTimestamp() {
        String secret = "whsec_test_secret_key_123456";
        String body = "{\"ok\":true}";
        long expiredTimestamp = Instant.now().getEpochSecond() - 600;

        String header = signer.sign(secret, expiredTimestamp, body);

        assertThat(signer.verify(secret, body, header, 300)).isFalse();
    }
}
