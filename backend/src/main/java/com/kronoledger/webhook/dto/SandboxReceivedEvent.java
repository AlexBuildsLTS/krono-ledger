package com.kronoledger.webhook.dto;

import java.time.Instant;

public record SandboxReceivedEvent(
        Instant receivedAt,
        String eventId,
        String deliveryId,
        String attemptNumber,
        String signatureHeader,
        boolean signatureValid,
        int httpStatusReturned,
        String payload
) {}
