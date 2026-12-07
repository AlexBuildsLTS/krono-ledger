package com.kronoledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.kronoledger.account.AccountStatus;
import com.kronoledger.account.AccountType;
import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.account.dto.UpdateAccountStatusRequest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class AccountApiIT extends AbstractIntegrationTest {

    private static final String DEMO_API_KEY =
            "kl_live_sandbox00000001.demo_secret_for_sandbox_testing_only_32ch";

    @LocalServerPort
    private int port;

    private RestClient client;

    @BeforeEach
    void setUp() {
        this.client = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory())
                .build();
    }

    @Test
    void rejectsMissingOrInvalidApiKeyWithProblemDetailAndCorrelationId() {
        var result = client.get()
                .uri("/api/v1/accounts")
                .exchange((req, res) -> new StatusAndHeaders(
                        res.getStatusCode().value(),
                        res.getHeaders().getFirst("X-Correlation-Id"),
                        new String(res.getBody().readAllBytes())
                ));

        assertThat(result.status()).isEqualTo(HttpStatus.UNAUTHORIZED.value());
        assertThat(result.correlationId()).isNotBlank();
        assertThat(result.body()).contains("\"errorCode\":\"UNAUTHORIZED\"");

        var badKey = client.get()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", "kl_live_sandbox00000001.wrong_secret_value")
                .exchange((req, res) -> res.getStatusCode().value());

        assertThat(badKey).isEqualTo(HttpStatus.UNAUTHORIZED.value());
    }

    @Test
    void createsListsFreezesAndPreventsDuplicateAccounts() {
        List<AccountResponse> seeded = client.get()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});

        assertThat(seeded).hasSizeGreaterThanOrEqualTo(4);

        String uniqueRef = "MERCHANT-" + UUID.randomUUID().toString().substring(0, 8);
        CreateAccountRequest req = new CreateAccountRequest(
                uniqueRef,
                "Stockholm Fintech AB",
                AccountType.LIABILITY,
                "SEK",
                false
        );

        AccountResponse created = client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(req)
                .retrieve()
                .body(AccountResponse.class);

        assertThat(created).isNotNull();
        assertThat(created.externalRef()).isEqualTo(uniqueRef);
        assertThat(created.balanceMinor()).isZero();
        assertThat(created.status()).isEqualTo(AccountStatus.ACTIVE);

        AccountResponse frozen = client.patch()
                .uri("/api/v1/accounts/{id}/status", created.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new UpdateAccountStatusRequest(AccountStatus.FROZEN))
                .retrieve()
                .body(AccountResponse.class);

        assertThat(frozen).isNotNull();
        assertThat(frozen.status()).isEqualTo(AccountStatus.FROZEN);

        var duplicate = client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(req)
                .exchange((r, res) -> new StatusAndHeaders(
                        res.getStatusCode().value(),
                        res.getHeaders().getFirst("X-Correlation-Id"),
                        new String(res.getBody().readAllBytes())
                ));

        assertThat(duplicate.status()).isEqualTo(HttpStatus.CONFLICT.value());
        assertThat(duplicate.body()).contains("\"errorCode\":\"DUPLICATE_RESOURCE\"");
    }

    @Test
    void rejectsInvalidCurrencyWithRfc9457ValidationError() {
        CreateAccountRequest badReq = new CreateAccountRequest(
                "BAD-CCY-" + UUID.randomUUID().toString().substring(0, 6),
                "Invalid Currency Test",
                AccountType.LIABILITY,
                "sek",
                false
        );

        var result = client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(badReq)
                .exchange((r, res) -> new StatusAndHeaders(
                        res.getStatusCode().value(),
                        res.getHeaders().getFirst("X-Correlation-Id"),
                        new String(res.getBody().readAllBytes())
                ));

        assertThat(result.status()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(result.body()).contains("\"errorCode\":\"VALIDATION_ERROR\"");
    }

    @Test
    void sanitizesUnsafeCorrelationIdAndReturns400ForMalformedUuid() {
        String malicious = "bad\",\"injected\":true";
        var result = client.get()
                .uri("/api/v1/accounts/not-a-valid-uuid")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("X-Correlation-Id", malicious)
                .exchange((req, res) -> new StatusAndHeaders(
                        res.getStatusCode().value(),
                        res.getHeaders().getFirst("X-Correlation-Id"),
                        new String(res.getBody().readAllBytes())
                ));

        assertThat(result.status()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(result.correlationId()).isNotBlank().isNotEqualTo(malicious);
        assertThat(result.body()).contains("\"errorCode\":\"INVALID_PARAMETER\"");
        assertThat(result.body()).doesNotContain("injected");
    }

    @Test
    void enforcesAccountClosureInvariantsAndEmitsRateLimitHeaders() {
        String uniqueRef = "CLOSE-" + UUID.randomUUID().toString().substring(0, 8);
        var createdResponse = client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateAccountRequest(uniqueRef, "Closable Account", AccountType.LIABILITY, "SEK", false))
                .retrieve()
                .toEntity(AccountResponse.class);

        assertThat(createdResponse.getHeaders().getFirst("X-RateLimit-Limit")).isNotBlank();
        assertThat(createdResponse.getHeaders().getFirst("X-RateLimit-Remaining")).isNotBlank();
        AccountResponse created = createdResponse.getBody();
        assertThat(created).isNotNull();

        AccountResponse closed = client.patch()
                .uri("/api/v1/accounts/{id}/status", created.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new UpdateAccountStatusRequest(AccountStatus.CLOSED))
                .retrieve()
                .body(AccountResponse.class);
        assertThat(closed).isNotNull();
        assertThat(closed.status()).isEqualTo(AccountStatus.CLOSED);

        int reopenStatus = client.patch()
                .uri("/api/v1/accounts/{id}/status", created.id())
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new UpdateAccountStatusRequest(AccountStatus.ACTIVE))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(reopenStatus).isEqualTo(HttpStatus.CONFLICT.value());

        // Seeded MERCHANT-ALPHA holds a non-zero balance and must not close.
        int closeFundedStatus = client.patch()
                .uri("/api/v1/accounts/{id}/status", UUID.fromString("00000000-0000-4000-8000-000000000101"))
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new UpdateAccountStatusRequest(AccountStatus.CLOSED))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(closeFundedStatus).isEqualTo(HttpStatus.CONFLICT.value());
    }

    private record StatusAndHeaders(int status, String correlationId, String body) {}
}
