package com.kronoledger.webhook.dto;

public record SandboxAckResponse(
        String mode,
        boolean signatureValid,
        int status
) {}
