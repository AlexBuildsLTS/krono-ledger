package com.kronoledger.webhook;

import java.util.UUID;

public record WebhookJobMessage(
        UUID outboxEventId,
        UUID tenantId,
        UUID endpointId,
        UUID deliveryId,
        String eventType,
        String payloadJson,
        int attemptNumber
) {
    public static WebhookJobMessage fanout(UUID outboxEventId, UUID tenantId, String eventType, String payloadJson) {
        return new WebhookJobMessage(outboxEventId, tenantId, null, null, eventType, payloadJson, 1);
    }

    public static WebhookJobMessage targeted(
            UUID outboxEventId,
            UUID tenantId,
            UUID endpointId,
            UUID deliveryId,
            String eventType,
            String payloadJson,
            int attemptNumber
    ) {
        return new WebhookJobMessage(outboxEventId, tenantId, endpointId, deliveryId, eventType, payloadJson, attemptNumber);
    }

    public WebhookJobMessage nextAttempt() {
        return new WebhookJobMessage(
                outboxEventId,
                tenantId,
                endpointId,
                deliveryId,
                eventType,
                payloadJson,
                attemptNumber + 1
        );
    }
}
