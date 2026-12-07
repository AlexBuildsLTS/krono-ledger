package com.kronoledger.webhook;

import com.kronoledger.common.config.RabbitMqConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Consumes webhook fanout and targeted delivery jobs from RabbitMQ.
 * Signs payloads with HMAC-SHA256, re-validates destination URLs against SSRF on every attempt,
 * routes failures through TTL retry queues, and dead-letters deliveries after five attempts.
 */
@Component
public class WebhookConsumer {

    private static final Logger log = LoggerFactory.getLogger(WebhookConsumer.class);
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_ERROR_LENGTH = 1000;

    private final JdbcClient jdbcClient;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final WebhookSigner webhookSigner;
    private final SsrfGuard ssrfGuard;
    private final MeterRegistry meterRegistry;
    private final HttpClient httpClient;
    private final int[] retryDelaysMs;

    public WebhookConsumer(
            JdbcClient jdbcClient,
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper,
            WebhookSigner webhookSigner,
            SsrfGuard ssrfGuard,
            MeterRegistry meterRegistry,
            @Value("${krono.webhooks.retry.delay1-ms:5000}") int delay1Ms,
            @Value("${krono.webhooks.retry.delay2-ms:30000}") int delay2Ms,
            @Value("${krono.webhooks.retry.delay3-ms:120000}") int delay3Ms,
            @Value("${krono.webhooks.retry.delay4-ms:600000}") int delay4Ms
    ) {
        this.jdbcClient = jdbcClient;
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.webhookSigner = webhookSigner;
        this.ssrfGuard = ssrfGuard;
        this.meterRegistry = meterRegistry;
        this.retryDelaysMs = new int[]{delay1Ms, delay2Ms, delay3Ms, delay4Ms};
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @RabbitListener(queues = RabbitMqConfig.WEBHOOK_DELIVER_QUEUE)
    public void onMessage(String rawJson) {
        WebhookJobMessage job = objectMapper.readValue(rawJson, WebhookJobMessage.class);
        if (job.endpointId() == null) {
            fanoutToSubscribedEndpoints(job);
            return;
        }
        deliverToEndpoint(job);
    }

    private void fanoutToSubscribedEndpoints(WebhookJobMessage event) {
        List<EndpointRow> endpoints = jdbcClient.sql("""
                SELECT id, target_url, signing_secret
                FROM webhook_endpoints
                WHERE tenant_id = :tenantId
                  AND is_active = TRUE
                  AND :eventType = ANY(subscribed_events)
                """)
                .param("tenantId", event.tenantId())
                .param("eventType", event.eventType())
                .query((rs, rowNum) -> new EndpointRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("target_url"),
                        rs.getString("signing_secret")
                ))
                .list();

        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        for (EndpointRow endpoint : endpoints) {
            // Guard against duplicate delivery rows if RabbitMQ redelivers a fanout message.
            Boolean alreadyEnqueued = jdbcClient.sql("""
                    SELECT EXISTS(
                        SELECT 1 FROM webhook_deliveries
                        WHERE outbox_event_id = :outboxEventId AND endpoint_id = :endpointId
                    )
                    """)
                    .param("outboxEventId", event.outboxEventId())
                    .param("endpointId", endpoint.id())
                    .query(Boolean.class)
                    .single();
            if (Boolean.TRUE.equals(alreadyEnqueued)) {
                continue;
            }

            UUID deliveryId = UUID.randomUUID();
            jdbcClient.sql("""
                    INSERT INTO webhook_deliveries (
                        id, outbox_event_id, endpoint_id, attempt_number, status, created_at
                    )
                    VALUES (:id, :outboxEventId, :endpointId, 1, 'PENDING', :now)
                    """)
                    .param("id", deliveryId)
                    .param("outboxEventId", event.outboxEventId())
                    .param("endpointId", endpoint.id())
                    .param("now", now)
                    .update();

            WebhookJobMessage targeted = WebhookJobMessage.targeted(
                    event.outboxEventId(),
                    event.tenantId(),
                    endpoint.id(),
                    deliveryId,
                    event.eventType(),
                    event.payloadJson(),
                    1
            );
            rabbitTemplate.convertAndSend(
                    RabbitMqConfig.RETRY_EXCHANGE,
                    RabbitMqConfig.DELIVER_ROUTING_KEY,
                    objectMapper.writeValueAsString(targeted)
            );
        }
    }

    private void deliverToEndpoint(WebhookJobMessage job) {
        Optional<String> currentStatus = jdbcClient.sql("""
                SELECT status FROM webhook_deliveries WHERE id = :id
                """)
                .param("id", job.deliveryId())
                .query(String.class)
                .optional();
        if (currentStatus.isEmpty() || "DELIVERED".equals(currentStatus.get())) {
            return;
        }

        Optional<EndpointRow> endpointOpt = jdbcClient.sql("""
                SELECT id, target_url, signing_secret
                FROM webhook_endpoints
                WHERE id = :id AND is_active = TRUE
                """)
                .param("id", job.endpointId())
                .query((rs, rowNum) -> new EndpointRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("target_url"),
                        rs.getString("signing_secret")
                ))
                .optional();

        if (endpointOpt.isEmpty()) {
            log.info("Skipping delivery {} because endpoint {} is inactive", job.deliveryId(), job.endpointId());
            return;
        }

        EndpointRow endpoint = endpointOpt.get();
        long startedAt = System.nanoTime();
        Integer httpStatus = null;
        String errorMessage = null;

        try {
            // Re-validate DNS and IP ranges right before dispatch to mitigate DNS rebinding.
            URI targetUri = ssrfGuard.validate(endpoint.targetUrl());
            String signature = webhookSigner.sign(
                    endpoint.signingSecret(),
                    Instant.now().getEpochSecond(),
                    job.payloadJson()
            );

            HttpRequest httpRequest = HttpRequest.newBuilder(targetUri)
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header(WebhookSigner.SIGNATURE_HEADER, signature)
                    .header("X-Krono-Event-Id", job.outboxEventId().toString())
                    .header("X-Krono-Delivery-Id", job.deliveryId().toString())
                    .header("X-Krono-Attempt", String.valueOf(job.attemptNumber()))
                    .POST(HttpRequest.BodyPublishers.ofString(job.payloadJson()))
                    .build();

            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            httpStatus = response.statusCode();
            int latencyMs = (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

            if (httpStatus >= 200 && httpStatus < 300) {
                OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
                jdbcClient.sql("""
                        UPDATE webhook_deliveries
                        SET status = 'DELIVERED',
                            attempt_number = :attempt,
                            http_status = :httpStatus,
                            latency_ms = :latencyMs,
                            error_message = NULL,
                            next_retry_at = NULL,
                            delivered_at = :now
                        WHERE id = :id
                        """)
                        .param("attempt", job.attemptNumber())
                        .param("httpStatus", httpStatus)
                        .param("latencyMs", latencyMs)
                        .param("now", now)
                        .param("id", job.deliveryId())
                        .update();
                meterRegistry.counter("krono.webhooks.delivered").increment();
                return;
            }
            errorMessage = "Remote endpoint responded with HTTP " + httpStatus;
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            errorMessage = truncateError(ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }

        int latencyMs = (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        handleFailure(job, httpStatus, latencyMs, errorMessage);
    }

    private void handleFailure(WebhookJobMessage job, Integer httpStatus, int latencyMs, String errorMessage) {
        if (job.attemptNumber() < MAX_ATTEMPTS) {
            int retryTier = Math.clamp(job.attemptNumber(), 1, retryDelaysMs.length);
            int delayMs = retryDelaysMs[retryTier - 1];
            OffsetDateTime nextRetryAt = OffsetDateTime.ofInstant(
                    Instant.now().plusMillis(delayMs),
                    ZoneOffset.UTC
            );

            jdbcClient.sql("""
                    UPDATE webhook_deliveries
                    SET status = 'RETRYING',
                        attempt_number = :attempt,
                        http_status = :httpStatus,
                        latency_ms = :latencyMs,
                        error_message = :errorMessage,
                        next_retry_at = :nextRetryAt
                    WHERE id = :id
                    """)
                    .param("attempt", job.attemptNumber())
                    .param("httpStatus", httpStatus)
                    .param("latencyMs", latencyMs)
                    .param("errorMessage", errorMessage)
                    .param("nextRetryAt", nextRetryAt)
                    .param("id", job.deliveryId())
                    .update();

            rabbitTemplate.convertAndSend(
                    RabbitMqConfig.RETRY_EXCHANGE,
                    "retry." + retryTier,
                    objectMapper.writeValueAsString(job.nextAttempt())
            );
            meterRegistry.counter("krono.webhooks.retried", "tier", String.valueOf(retryTier)).increment();
        } else {
            jdbcClient.sql("""
                    UPDATE webhook_deliveries
                    SET status = 'DEAD_LETTERED',
                        attempt_number = :attempt,
                        http_status = :httpStatus,
                        latency_ms = :latencyMs,
                        error_message = :errorMessage,
                        next_retry_at = NULL
                    WHERE id = :id
                    """)
                    .param("attempt", job.attemptNumber())
                    .param("httpStatus", httpStatus)
                    .param("latencyMs", latencyMs)
                    .param("errorMessage", errorMessage)
                    .param("id", job.deliveryId())
                    .update();

            rabbitTemplate.convertAndSend(
                    RabbitMqConfig.DLX_EXCHANGE,
                    RabbitMqConfig.DLQ_ROUTING_KEY,
                    objectMapper.writeValueAsString(job)
            );
            meterRegistry.counter("krono.webhooks.dead_lettered").increment();
            log.warn(
                    "Webhook delivery {} dead-lettered after {} attempts: {}",
                    job.deliveryId(),
                    job.attemptNumber(),
                    errorMessage
            );
        }
    }

    private static String truncateError(String message) {
        if (message == null || message.length() <= MAX_ERROR_LENGTH) {
            return message;
        }
        return message.substring(0, MAX_ERROR_LENGTH);
    }

    private record EndpointRow(UUID id, String targetUrl, String signingSecret) {}
}
