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
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Component
public class OutboxRelayWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayWorker.class);
    private static final int MAX_OUTBOX_RETRIES = 10;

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
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${krono.outbox.poll-interval-ms:500}")
    @Transactional
    public void relayPendingEvents() {
        List<PendingOutboxRow> pending = jdbcClient.sql("""
                SELECT id, tenant_id, event_type, payload::text AS payload_text, retry_count
                FROM outbox_events
                WHERE status = 'PENDING' AND available_at <= NOW()
                ORDER BY created_at ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """)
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
        try {
            WebhookJobMessage message = WebhookJobMessage.fanout(
                    row.id(),
                    row.tenantId(),
                    row.eventType(),
                    row.payloadText()
            );
            String json = objectMapper.writeValueAsString(message);
            CorrelationData correlation = new CorrelationData(row.id().toString());
            rabbitTemplate.convertAndSend(RabbitMqConfig.EVENTS_EXCHANGE, row.eventType(), json, correlation);

            CorrelationData.Confirm confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (confirm == null || !confirm.ack()) {
                throw new IllegalStateException("RabbitMQ broker NACK for outbox event " + row.id());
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
            int nextRetry = row.retryCount() + 1;
            String nextStatus = nextRetry >= MAX_OUTBOX_RETRIES ? "FAILED" : "PENDING";
            OffsetDateTime nextAvailable = now.plusSeconds(Math.min(60L, 1L << Math.min(nextRetry, 6)));

            jdbcClient.sql("""
                    UPDATE outbox_events
                    SET status = :status, retry_count = :retryCount, available_at = :availableAt
                    WHERE id = :id
                    """)
                    .param("status", nextStatus)
                    .param("retryCount", nextRetry)
                    .param("availableAt", nextAvailable)
                    .param("id", row.id())
                    .update();

            meterRegistry.counter("krono.outbox.publish_errors").increment();
            log.warn("Failed to relay outbox event {} (attempt {}): {}", row.id(), nextRetry, ex.getClass().getSimpleName() + ": " + ex.getMessage());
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
