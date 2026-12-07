package com.kronoledger.webhook;

import com.kronoledger.webhook.dto.SandboxAckResponse;
import com.kronoledger.webhook.dto.SandboxEventsResponse;
import com.kronoledger.webhook.dto.SandboxModeRequest;
import com.kronoledger.webhook.dto.SandboxModeResponse;
import com.kronoledger.webhook.dto.SandboxReceivedEvent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/sandbox/webhook-sink")
@Tag(name = "Webhook Sandbox", description = "Simulated merchant webhook receiver for live retry & DLQ demonstrations")
public class WebhookSandboxController {

    private static final int MAX_EVENTS = 50;

    private final JdbcClient jdbcClient;
    private final WebhookSigner webhookSigner;
    private final AtomicReference<String> mode = new AtomicReference<>("HEALTHY");
    private final AtomicInteger delayMs = new AtomicInteger(0);
    private final ConcurrentLinkedDeque<SandboxReceivedEvent> receivedEvents = new ConcurrentLinkedDeque<>();

    public WebhookSandboxController(JdbcClient jdbcClient, WebhookSigner webhookSigner) {
        this.jdbcClient = jdbcClient;
        this.webhookSigner = webhookSigner;
    }

    @PostMapping
    @Operation(summary = "Receive a signed webhook delivery in the built-in sandbox")
    public ResponseEntity<SandboxAckResponse> receiveWebhook(
            @RequestBody String rawPayload,
            @RequestHeader(value = "X-Krono-Event-Id", required = false) String eventId,
            @RequestHeader(value = "X-Krono-Delivery-Id", required = false) String deliveryId,
            @RequestHeader(value = "X-Krono-Attempt", required = false) String attempt,
            @RequestHeader(value = WebhookSigner.SIGNATURE_HEADER, required = false) String signatureHeader)
            throws InterruptedException {
        String currentMode = mode.get();
        if ("SLOW".equalsIgnoreCase(currentMode) && delayMs.get() > 0) {
            Thread.sleep(delayMs.get());
        }

        boolean signatureValid = verifyAgainstRegisteredSecret(deliveryId, rawPayload, signatureHeader);
        int statusToReturn = "FAILING".equalsIgnoreCase(currentMode)
                ? HttpStatus.INTERNAL_SERVER_ERROR.value()
                : HttpStatus.OK.value();

        receivedEvents.addFirst(new SandboxReceivedEvent(
                Instant.now(),
                eventId,
                deliveryId,
                attempt,
                signatureHeader,
                signatureValid,
                statusToReturn,
                rawPayload));
        while (receivedEvents.size() > MAX_EVENTS) {
            receivedEvents.pollLast();
        }

        return ResponseEntity.status(statusToReturn)
                .body(new SandboxAckResponse(currentMode, signatureValid, statusToReturn));
    }

    @PostMapping("/mode")
    @Operation(summary = "Set sandbox receiver mode: HEALTHY (200), FAILING (500), or SLOW")
    public SandboxModeResponse setMode(@Valid @RequestBody SandboxModeRequest request) {
        String normalized = request.mode().trim().toUpperCase();
        if (!"HEALTHY".equals(normalized) && !"FAILING".equals(normalized) && !"SLOW".equals(normalized)) {
            normalized = "HEALTHY";
        }
        mode.set(normalized);
        delayMs.set(request.delayMs() == null ? 0 : request.delayMs());
        return new SandboxModeResponse(mode.get(), delayMs.get());
    }

    @GetMapping("/events")
    @Operation(summary = "Inspect recent webhook payloads received by the sandbox sink")
    public SandboxEventsResponse getEvents() {
        return new SandboxEventsResponse(mode.get(), delayMs.get(), List.copyOf(receivedEvents));
    }

    @DeleteMapping("/events")
    @Operation(summary = "Clear recorded sandbox webhook events")
    public ResponseEntity<Void> clearEvents() {
        receivedEvents.clear();
        return ResponseEntity.noContent().build();
    }

    private boolean verifyAgainstRegisteredSecret(String deliveryIdHeader, String rawPayload, String signatureHeader) {
        if (deliveryIdHeader == null || deliveryIdHeader.isBlank()) {
            return false;
        }
        try {
            UUID deliveryId = UUID.fromString(deliveryIdHeader.trim());
            Optional<String> secret = jdbcClient.sql("""
                    SELECT we.signing_secret
                    FROM webhook_deliveries wd
                    JOIN webhook_endpoints we ON we.id = wd.endpoint_id
                    WHERE wd.id = :deliveryId
                    """)
                    .param("deliveryId", deliveryId)
                    .query(String.class)
                    .optional();
            return secret.map(s -> webhookSigner.verify(s, rawPayload, signatureHeader, 300)).orElse(false);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
