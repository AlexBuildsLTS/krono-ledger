package com.kronoledger.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.kronoledger.common.error.DomainException;
import com.kronoledger.webhook.SsrfGuard;
import org.junit.jupiter.api.Test;

class SsrfGuardTest {

    @Test
    void blocksLoopbackPrivateCidrsMetadataAndNonHttpsInStrictMode() {
        SsrfGuard strictGuard = new SsrfGuard(false);

        assertThatThrownBy(() -> strictGuard.validate("http://127.0.0.1:8080/api/v1/sandbox/webhook-sink"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://localhost/hook"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://169.254.169.254/latest/meta-data"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://10.0.0.5/internal"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://192.168.1.1/admin"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://0.0.0.0/hook"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://[fc00::1]/hook"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://[fd12:3456::1]/hook"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("https://user:pass@example.com/hook"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> strictGuard.validate("http://example.com/webhook"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
    }

    @Test
    void allowsOnlyExplicitSandboxPathWhenLocalSandboxEnabled() {
        SsrfGuard sandboxGuard = new SsrfGuard(true);

        assertThat(sandboxGuard.validate("http://localhost:8080/api/v1/sandbox/webhook-sink").getPath())
                .isEqualTo("/api/v1/sandbox/webhook-sink");

        // Arbitrary local paths remain blocked even in sandbox mode
        assertThatThrownBy(() -> sandboxGuard.validate("http://localhost:8080/actuator/env"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
        assertThatThrownBy(() -> sandboxGuard.validate("https://169.254.169.254/latest/meta-data"))
                .isInstanceOf(DomainException.InvalidWebhookUrl.class);
    }
}
