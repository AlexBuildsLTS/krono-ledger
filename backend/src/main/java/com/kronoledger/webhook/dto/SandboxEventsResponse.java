package com.kronoledger.webhook.dto;

import java.util.List;

public record SandboxEventsResponse(
        String mode,
        int delayMs,
        List<SandboxReceivedEvent> events
) {}
