package com.kronoledger.webhook.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record WebhookEndpointResponse(
        UUID id,
        String targetUrl,
        List<String> subscribedEvents,
        boolean active,
        String signingSecret,
        Instant createdAt
) {}
