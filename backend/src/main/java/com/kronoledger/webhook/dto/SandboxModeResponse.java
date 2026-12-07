package com.kronoledger.webhook.dto;

public record SandboxModeResponse(
        String mode,
        int delayMs
) {}
