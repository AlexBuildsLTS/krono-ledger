package com.kronoledger.outbox;

import com.kronoledger.common.config.RabbitMqConfig;
import com.kronoledger.webhook.WebhookJobMessage;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Relays committed {@code outbox_events} rows to RabbitMQ with correlated publisher confirms.
 * Uses {@code FOR NO KEY UPDATE SKIP LOCKED} so concurrent relay instances never double-claim rows
 * while avoiding contention with foreign-key checks from downstream {@code webhook_deliveries} inserts.
 */
@Component
public class OutboxRelayWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayWorker.class);
    private static final int MAX_OUTBOX_RETRIES = 10;
    private static final long CONFIRM_TIMEOUT_SECONDS = 5L;

    private final JdbcClient jdbcClient;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final int batchSize;

    public OutboxRelayWorker(
            JdbcClient jdbcClient,
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            @Value("${krono.outbox.batch-size:50}") int batchSize
    ) {
        this.jdbcClient = jdbcClient;
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.batchSize = Math.clamp(batchSize, 1, 500);
    }

    @Scheduled(fixedDelayString = "${krono.outbox.poll-interval-ms:500}")
    @Transactional
    public void relayPendingEvents() {
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        List<PendingOutboxRow> pending = jdbcClient.sql("""
                SELECT id, tenant_id, event_type, payload::text AS payload_text, retry_count
                FROM outbox_events
                WHERE status = 'PENDING' AND available_at <= :now
                ORDER BY available_at ASC, created_at ASC
                LIMIT :batchSize
                FOR NO KEY UPDATE SKIP LOCKED
                """)
                .param("now", now)
                .param("batchSize", batchSize)
                .query((rs, rowNum) -> new PendingOutboxRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("tenant_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload_text"),
                        rs.getInt("retry_count")
                ))
                .list();

        for (PendingOutboxRow row : pending) {
            publishSingle(row);
        }
    }

    private void publishSingle(PendingOutboxRow row) {
        OffsetDateTime now = OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC);
        int nextAttempt = row.retryCount() + 1;

        try {
            WebhookJobMessage envelope = WebhookJobMessage.fanout(
                    row.id(),
                    row.tenantId(),
                    row.eventType(),
                    row.payloadText()
            );
            String json = objectMapper.writeValueAsString(envelope);
            CorrelationData correlation = new CorrelationData(row.id().toString() + ":" + nextAttempt);

            rabbitTemplate.convertAndSend(
                    RabbitMqConfig.EVENTS_EXCHANGE,
                    row.eventType(),
                    json,
                    message -> {
                        message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                        message.getMessageProperties().setMessageId(row.id().toString());
                        return message;
                    },
                    correlation
            );

            CorrelationData.Confirm confirm = correlation.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (confirm == null || !confirm.ack()) {
                String reason = confirm == null ? "no confirm received" : confirm.reason();
                throw new IllegalStateException("RabbitMQ broker NACK for outbox event " + row.id() + ": " + reason);
            }
            // With mandatory=true, RabbitMQ emits basic.return before basic.ack for unroutable messages.
            if (correlation.getReturned() != null) {
                throw new IllegalStateException(
                        "RabbitMQ returned unroutable outbox event " + row.id()
                                + " (" + correlation.getReturned().getReplyText() + ")"
                );
            }

            jdbcClient.sql("""
                    UPDATE outbox_events
                    SET status = 'PUBLISHED', published_at = :now
                    WHERE id = :id
                    """)
                    .param("now", now)
                    .param("id", row.id())
                    .update();

            meterRegistry.counter("krono.outbox.published", "eventType", row.eventType()).increment();
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String nextStatus = nextAttempt >= MAX_OUTBOX_RETRIES ? "FAILED" : "PENDING";
            OffsetDateTime nextAvailable = now.plusSeconds(Math.min(60L, 1L << Math.min(nextAttempt, 6)));

            jdbcClient.sql("""
                    UPDATE outbox_events
                    SET status = :status, retry_count = :retryCount, available_at = :availableAt
                    WHERE id = :id
                    """)
                    .param("status", nextStatus)
                    .param("retryCount", nextAttempt)
                    .param("availableAt", nextAvailable)
                    .param("id", row.id())
                    .update();

            meterRegistry.counter("krono.outbox.publish_errors").increment();
            log.warn(
                    "Failed to relay outbox event {} (attempt {}): {}: {}",
                    row.id(),
                    nextAttempt,
                    ex.getClass().getSimpleName(),
                    ex.getMessage()
            );
        }
    }

    private record PendingOutboxRow(
            UUID id,
            UUID tenantId,
            String eventType,
            String payloadText,
            int retryCount
    ) {}
}
