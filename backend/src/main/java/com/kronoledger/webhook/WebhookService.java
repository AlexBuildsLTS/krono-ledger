package com.kronoledger.webhook;

import com.kronoledger.common.config.RabbitMqConfig;
import com.kronoledger.common.error.DomainException;
import com.kronoledger.webhook.dto.CreateWebhookEndpointRequest;
import com.kronoledger.webhook.dto.WebhookDeliveryResponse;
import com.kronoledger.webhook.dto.WebhookEndpointResponse;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** Manages webhook endpoint registrations, delivery inspection, and locked DLQ replay. */
@Service
public class WebhookService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final List<String> DEFAULT_EVENTS = List.of("transfer.completed", "transfer.reversed");
    private static final Set<String> SUPPORTED_EVENTS = Set.copyOf(DEFAULT_EVENTS);

    private final JdbcClient jdbcClient;
    private final SsrfGuard ssrfGuard;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    public WebhookService(
            JdbcClient jdbcClient,
            SsrfGuard ssrfGuard,
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper
    ) {
        this.jdbcClient = jdbcClient;
        this.ssrfGuard = ssrfGuard;
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public WebhookEndpointResponse createEndpoint(UUID tenantId, CreateWebhookEndpointRequest request) {
        String validatedUrl = ssrfGuard.validate(request.targetUrl()).toString();
        List<String> events = resolveSubscribedEvents(request.subscribedEvents());

        UUID id = UUID.randomUUID();
        String secret = generateSigningSecret();
        Instant nowInstant = Instant.now();
        OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);

        jdbcClient.sql("""
                INSERT INTO webhook_endpoints (
                    id, tenant_id, target_url, signing_secret, subscribed_events, is_active, created_at
                )
                VALUES (
                    :id, :tenantId, :targetUrl, :secret, string_to_array(:eventsCsv, ','), TRUE, :now
                )
                """)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("targetUrl", validatedUrl)
                .param("secret", secret)
                .param("eventsCsv", String.join(",", events))
                .param("now", now)
                .update();

        return new WebhookEndpointResponse(id, validatedUrl, events, true, secret, nowInstant);
    }

    @Transactional(readOnly = true)
    public List<WebhookEndpointResponse> listEndpoints(UUID tenantId) {
        return jdbcClient.sql("""
                SELECT id, target_url, array_to_string(subscribed_events, ',') AS events_csv, is_active, created_at
                FROM webhook_endpoints
                WHERE tenant_id = :tenantId
                ORDER BY created_at DESC
                """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new WebhookEndpointResponse(
                        rs.getObject("id", UUID.class),
                        rs.getString("target_url"),
                        parseEvents(rs.getString("events_csv")),
                        rs.getBoolean("is_active"),
                        null,
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()
                ))
                .list();
    }

    @Transactional
    public void deactivateEndpoint(UUID tenantId, UUID endpointId) {
        int updated = jdbcClient.sql("""
                UPDATE webhook_endpoints
                SET is_active = FALSE
                WHERE id = :id AND tenant_id = :tenantId
                """)
                .param("id", endpointId)
                .param("tenantId", tenantId)
                .update();
        if (updated == 0) {
            throw new DomainException.ResourceNotFound("Webhook endpoint not found: " + endpointId);
        }
    }

    @Transactional(readOnly = true)
    public List<WebhookDeliveryResponse> listDeliveries(UUID tenantId, WebhookDeliveryStatus status, int limit) {
        int safeLimit = Math.clamp(limit, 1, 200);
        String sql = status == null
                ? """
                  SELECT wd.id, wd.outbox_event_id, wd.endpoint_id, we.target_url, oe.event_type,
                         wd.attempt_number, wd.status, wd.http_status, wd.latency_ms,
                         wd.error_message, wd.next_retry_at, wd.delivered_at, wd.created_at
                  FROM webhook_deliveries wd
                  JOIN webhook_endpoints we ON we.id = wd.endpoint_id
                  JOIN outbox_events oe ON oe.id = wd.outbox_event_id
                  WHERE we.tenant_id = :tenantId
                  ORDER BY wd.created_at DESC
                  LIMIT :limit
                  """
                : """
                  SELECT wd.id, wd.outbox_event_id, wd.endpoint_id, we.target_url, oe.event_type,
                         wd.attempt_number, wd.status, wd.http_status, wd.latency_ms,
                         wd.error_message, wd.next_retry_at, wd.delivered_at, wd.created_at
                  FROM webhook_deliveries wd
                  JOIN webhook_endpoints we ON we.id = wd.endpoint_id
                  JOIN outbox_events oe ON oe.id = wd.outbox_event_id
                  WHERE we.tenant_id = :tenantId AND wd.status = :status
                  ORDER BY wd.created_at DESC
                  LIMIT :limit
                  """;

        var spec = jdbcClient.sql(sql).param("tenantId", tenantId).param("limit", safeLimit);
        if (status != null) {
            spec = spec.param("status", status.name());
        }

        return spec.query((rs, rowNum) -> new WebhookDeliveryResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("outbox_event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getString("target_url"),
                        rs.getString("event_type"),
                        rs.getInt("attempt_number"),
                        WebhookDeliveryStatus.valueOf(rs.getString("status")),
                        (Integer) rs.getObject("http_status"),
                        (Integer) rs.getObject("latency_ms"),
                        rs.getString("error_message"),
                        toInstant(rs.getObject("next_retry_at", OffsetDateTime.class)),
                        toInstant(rs.getObject("delivered_at", OffsetDateTime.class)),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class))
                ))
                .list();
    }

    @Transactional
    public void replayDeadLetteredDelivery(UUID tenantId, UUID deliveryId) {
        ReplayContext ctx = jdbcClient.sql("""
                SELECT wd.id, wd.outbox_event_id, wd.endpoint_id, wd.status, oe.event_type, oe.payload::text AS payload_text
                FROM webhook_deliveries wd
                JOIN webhook_endpoints we ON we.id = wd.endpoint_id
                JOIN outbox_events oe ON oe.id = wd.outbox_event_id
                WHERE wd.id = :deliveryId AND we.tenant_id = :tenantId
                FOR UPDATE OF wd
                """)
                .param("deliveryId", deliveryId)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new ReplayContext(
                        rs.getObject("id", UUID.class),
                        rs.getObject("outbox_event_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        WebhookDeliveryStatus.valueOf(rs.getString("status")),
                        rs.getString("event_type"),
                        rs.getString("payload_text")
                ))
                .optional()
                .orElseThrow(() -> new DomainException.ResourceNotFound("Webhook delivery not found: " + deliveryId));

        if (ctx.status() != WebhookDeliveryStatus.DEAD_LETTERED) {
            throw new DomainException.InvalidState(
                    "Only DEAD_LETTERED deliveries can be replayed; current status is " + ctx.status()
            );
        }

        jdbcClient.sql("""
                UPDATE webhook_deliveries
                SET status = 'PENDING', attempt_number = 1, error_message = NULL, next_retry_at = NULL
                WHERE id = :id
                """)
                .param("id", deliveryId)
                .update();

        WebhookJobMessage message = WebhookJobMessage.targeted(
                ctx.outboxEventId(),
                tenantId,
                ctx.endpointId(),
                ctx.deliveryId(),
                ctx.eventType(),
                ctx.payloadText(),
                1
        );
        rabbitTemplate.convertAndSend(
                RabbitMqConfig.RETRY_EXCHANGE,
                RabbitMqConfig.DELIVER_ROUTING_KEY,
                objectMapper.writeValueAsString(message)
        );
    }

    private static List<String> resolveSubscribedEvents(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return DEFAULT_EVENTS;
        }
        List<String> normalized = requested.stream()
                .filter(e -> e != null && !e.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            throw new DomainException.InvalidTransfer("At least one valid subscribed event is required");
        }
        for (String event : normalized) {
            if (!SUPPORTED_EVENTS.contains(event)) {
                throw new DomainException.InvalidTransfer("Unsupported webhook event type: " + event);
            }
        }
        return normalized;
    }

    private static String generateSigningSecret() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return "whsec_" + HexFormat.of().formatHex(bytes);
    }

    private static List<String> parseEvents(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isBlank()).toList();
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }

    private record ReplayContext(
            UUID deliveryId,
            UUID outboxEventId,
            UUID endpointId,
            WebhookDeliveryStatus status,
            String eventType,
            String payloadText
    ) {}
}
