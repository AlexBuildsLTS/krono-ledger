package com.kronoledger.webhook.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public record SandboxModeRequest(
        @NotBlank String mode,
        @Min(0) @Max(5000) Integer delayMs
) {}
