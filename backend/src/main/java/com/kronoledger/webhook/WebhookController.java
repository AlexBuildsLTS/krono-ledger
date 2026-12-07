package com.kronoledger.webhook;

import com.kronoledger.security.TenantPrincipal;
import com.kronoledger.webhook.dto.CreateWebhookEndpointRequest;
import com.kronoledger.webhook.dto.WebhookDeliveryResponse;
import com.kronoledger.webhook.dto.WebhookEndpointResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/webhooks")
@Tag(name = "Webhooks & DLQ", description = "HMAC-SHA256 webhook endpoints, delivery logs, and dead-letter replay")
public class WebhookController {

    private final WebhookService webhookService;

    public WebhookController(WebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/endpoints")
    @Operation(summary = "Register a webhook endpoint (returns signing secret once)")
    public ResponseEntity<WebhookEndpointResponse> createEndpoint(
            @AuthenticationPrincipal TenantPrincipal principal,
            @Valid @RequestBody CreateWebhookEndpointRequest request
    ) {
        WebhookEndpointResponse created = webhookService.createEndpoint(principal.tenantId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/endpoints")
    @Operation(summary = "List registered webhook endpoints for tenant")
    public List<WebhookEndpointResponse> listEndpoints(@AuthenticationPrincipal TenantPrincipal principal) {
        return webhookService.listEndpoints(principal.tenantId());
    }

    @DeleteMapping("/endpoints/{endpointId}")
    @Operation(summary = "Deactivate a webhook endpoint")
    public ResponseEntity<Void> deactivateEndpoint(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID endpointId
    ) {
        webhookService.deactivateEndpoint(principal.tenantId(), endpointId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/deliveries")
    @Operation(summary = "List webhook delivery attempts with optional status filter")
    public List<WebhookDeliveryResponse> listDeliveries(
            @AuthenticationPrincipal TenantPrincipal principal,
            @RequestParam(required = false) WebhookDeliveryStatus status,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return webhookService.listDeliveries(principal.tenantId(), status, limit);
    }

    @PostMapping("/dlq/{deliveryId}/replay")
    @Operation(summary = "Re-enqueue a DEAD_LETTERED webhook delivery back into RabbitMQ")
    public ResponseEntity<Void> replayDlq(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID deliveryId
    ) {
        webhookService.replayDeadLetteredDelivery(principal.tenantId(), deliveryId);
        return ResponseEntity.accepted().build();
    }
}
