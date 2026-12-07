package com.kronoledger.webhook.dto;

import com.kronoledger.webhook.WebhookDeliveryStatus;
import java.time.Instant;
import java.util.UUID;

public record WebhookDeliveryResponse(
        UUID id,
        UUID outboxEventId,
        UUID endpointId,
        String targetUrl,
        String eventType,
        int attemptNumber,
        WebhookDeliveryStatus status,
        Integer httpStatus,
        Integer latencyMs,
        String errorMessage,
        Instant nextRetryAt,
        Instant deliveredAt,
        Instant createdAt
) {}
