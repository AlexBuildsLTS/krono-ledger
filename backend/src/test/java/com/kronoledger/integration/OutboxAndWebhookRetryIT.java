package com.kronoledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.kronoledger.account.AccountType;
import com.kronoledger.account.dto.AccountResponse;
import com.kronoledger.account.dto.CreateAccountRequest;
import com.kronoledger.ledger.dto.JournalEntryResponse;
import com.kronoledger.ledger.dto.TransferRequest;
import com.kronoledger.webhook.WebhookDeliveryStatus;
import com.kronoledger.webhook.dto.CreateWebhookEndpointRequest;
import com.kronoledger.webhook.dto.SandboxEventsResponse;
import com.kronoledger.webhook.dto.SandboxModeRequest;
import com.kronoledger.webhook.dto.WebhookDeliveryResponse;
import com.kronoledger.webhook.dto.WebhookEndpointResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class OutboxAndWebhookRetryIT extends AbstractIntegrationTest {

    private static final String DEMO_API_KEY =
            "kl_live_sandbox00000001.demo_secret_for_sandbox_testing_only_32ch";

    @LocalServerPort
    private int port;

    private RestClient client;
    private final List<UUID> createdEndpointIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.client = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .requestFactory(new JdkClientHttpRequestFactory())
                .build();
        setSandboxMode("HEALTHY", 0);
        client.delete()
                .uri("/api/v1/sandbox/webhook-sink/events")
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .toBodilessEntity();
    }

    @AfterEach
    void tearDown() {
        setSandboxMode("HEALTHY", 0);
        for (UUID endpointId : createdEndpointIds) {
            client.delete()
                    .uri("/api/v1/webhooks/endpoints/{id}", endpointId)
                    .header("X-Api-Key", DEMO_API_KEY)
                    .exchange((req, res) -> res.getStatusCode().value());
        }
        createdEndpointIds.clear();
    }

    @Test
    void retriesFailingWebhookToDlqThenSucceedsWithValidHmacOnManualReplay() {
        String sandboxUrl = "http://localhost:" + port + "/api/v1/sandbox/webhook-sink";
        WebhookEndpointResponse endpoint = client.post()
                .uri("/api/v1/webhooks/endpoints")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateWebhookEndpointRequest(sandboxUrl, List.of("transfer.completed")))
                .retrieve()
                .body(WebhookEndpointResponse.class);

        assertThat(endpoint).isNotNull();
        assertThat(endpoint.signingSecret()).startsWith("whsec_");
        createdEndpointIds.add(endpoint.id());

        setSandboxMode("FAILING", 0);

        AccountResponse clearing = createAccount("CLR-WH-" + shortId(), AccountType.EXTERNAL_CLEARING, true);
        AccountResponse dest = createAccount("DST-WH-" + shortId(), AccountType.LIABILITY, false);

        JournalEntryResponse entry = client.post()
                .uri("/api/v1/transfers")
                .header("X-Api-Key", DEMO_API_KEY)
                .header("Idempotency-Key", "wh-tx-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(clearing.id(), dest.id(), 2_500L, "SEK", "WH-REF-1", "Webhook DLQ test", Map.of()))
                .retrieve()
                .body(JournalEntryResponse.class);
        assertThat(entry).isNotNull();

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    List<WebhookDeliveryResponse> dlqList = listDeliveries(WebhookDeliveryStatus.DEAD_LETTERED);
                    assertThat(dlqList)
                            .anySatisfy(d -> {
                                assertThat(d.endpointId()).isEqualTo(endpoint.id());
                                assertThat(d.attemptNumber()).isEqualTo(5);
                                assertThat(d.httpStatus()).isEqualTo(500);
                            });
                });

        UUID dlqDeliveryId = listDeliveries(WebhookDeliveryStatus.DEAD_LETTERED).stream()
                .filter(d -> d.endpointId().equals(endpoint.id()))
                .findFirst()
                .orElseThrow()
                .id();

        setSandboxMode("HEALTHY", 0);
        int replayStatus = client.post()
                .uri("/api/v1/webhooks/dlq/{id}/replay", dlqDeliveryId)
                .header("X-Api-Key", DEMO_API_KEY)
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(replayStatus).isEqualTo(202);

        await().atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    List<WebhookDeliveryResponse> delivered = listDeliveries(WebhookDeliveryStatus.DELIVERED);
                    assertThat(delivered)
                            .anySatisfy(d -> {
                                assertThat(d.id()).isEqualTo(dlqDeliveryId);
                                assertThat(d.httpStatus()).isEqualTo(200);
                                assertThat(d.deliveredAt()).isNotNull();
                            });
                });

        SandboxEventsResponse sandboxEvents = client.get()
                .uri("/api/v1/sandbox/webhook-sink/events")
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .body(SandboxEventsResponse.class);

        assertThat(sandboxEvents).isNotNull();
        assertThat(sandboxEvents.events()).anySatisfy(e -> {
            assertThat(e.deliveryId()).isEqualTo(dlqDeliveryId.toString());
            assertThat(e.httpStatusReturned()).isEqualTo(200);
            assertThat(e.signatureValid()).isTrue();
        });
    }

    @Test
    void rejectsSsrfTargetUrlWith400ProblemDetail() {
        int status = client.post()
                .uri("/api/v1/webhooks/endpoints")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateWebhookEndpointRequest("https://169.254.169.254/latest/meta-data", List.of("transfer.completed")))
                .exchange((req, res) -> res.getStatusCode().value());

        assertThat(status).isEqualTo(400);
    }

    @Test
    void rejectsUnsupportedWebhookEventTypeWith400() {
        String sandboxUrl = "http://localhost:" + port + "/api/v1/sandbox/webhook-sink";
        int status = client.post()
                .uri("/api/v1/webhooks/endpoints")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateWebhookEndpointRequest(sandboxUrl, List.of("account.deleted")))
                .exchange((req, res) -> res.getStatusCode().value());

        assertThat(status).isEqualTo(400);
    }

    private void setSandboxMode(String mode, int delayMs) {
        client.post()
                .uri("/api/v1/sandbox/webhook-sink/mode")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new SandboxModeRequest(mode, delayMs))
                .retrieve()
                .toBodilessEntity();
    }

    private List<WebhookDeliveryResponse> listDeliveries(WebhookDeliveryStatus status) {
        return client.get()
                .uri(uriBuilder -> uriBuilder.path("/api/v1/webhooks/deliveries")
                        .queryParam("status", status.name())
                        .build())
                .header("X-Api-Key", DEMO_API_KEY)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    private AccountResponse createAccount(String ref, AccountType type, boolean allowNegative) {
        return client.post()
                .uri("/api/v1/accounts")
                .header("X-Api-Key", DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CreateAccountRequest(ref, ref, type, "SEK", allowNegative))
                .retrieve()
                .body(AccountResponse.class);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
