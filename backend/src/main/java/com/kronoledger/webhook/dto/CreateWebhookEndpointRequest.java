package com.kronoledger.webhook.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

public record CreateWebhookEndpointRequest(
        @NotBlank @Size(max = 512) String targetUrl,
        List<String> subscribedEvents
) {}
