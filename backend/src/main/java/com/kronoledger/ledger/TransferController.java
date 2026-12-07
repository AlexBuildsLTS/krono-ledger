package com.kronoledger.ledger;

import com.kronoledger.ledger.dto.JournalEntryResponse;
import com.kronoledger.ledger.dto.LedgerLineResponse;
import com.kronoledger.ledger.dto.ReconciliationReportResponse;
import com.kronoledger.ledger.dto.ReversalRequest;
import com.kronoledger.ledger.dto.TransferRequest;
import com.kronoledger.security.TenantPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@Tag(name = "Ledger & Transfers", description = "Atomic double-entry transfers, immutable reversals, and zero-sum reconciliation")
public class TransferController {

    private final TransferService transferService;
    private final ReversalService reversalService;
    private final ReconciliationService reconciliationService;

    public TransferController(
            TransferService transferService,
            ReversalService reversalService,
            ReconciliationService reconciliationService
    ) {
        this.transferService = transferService;
        this.reversalService = reversalService;
        this.reconciliationService = reconciliationService;
    }

    @PostMapping("/transfers")
    @Operation(summary = "Execute an atomic idempotent double-entry transfer")
    public ResponseEntity<JournalEntryResponse> createTransfer(
            @AuthenticationPrincipal TenantPrincipal principal,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody TransferRequest request
    ) {
        TransferService.TransferExecutionResult result = transferService.executeTransfer(
                principal.tenantId(),
                idempotencyKey,
                request
        );
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("X-Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.entry());
    }

    @GetMapping("/transfers/{entryId}")
    @Operation(summary = "Fetch a posted journal entry with its balanced ledger lines")
    public JournalEntryResponse getJournalEntry(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID entryId
    ) {
        return transferService.getJournalEntry(principal.tenantId(), entryId);
    }

    @PostMapping("/transfers/{entryId}/reverse")
    @Operation(summary = "Post an immutable compensating reversal for a posted journal entry")
    public ResponseEntity<JournalEntryResponse> reverseEntry(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID entryId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody(required = false) ReversalRequest request
    ) {
        TransferService.TransferExecutionResult result = reversalService.reverseEntry(
                principal.tenantId(),
                entryId,
                idempotencyKey,
                request
        );
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("X-Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.entry());
    }

    @GetMapping("/accounts/{accountId}/ledger")
    @Operation(summary = "List immutable ledger lines for an account")
    public List<LedgerLineResponse> getAccountLedger(
            @AuthenticationPrincipal TenantPrincipal principal,
            @PathVariable UUID accountId,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return transferService.getAccountLedger(principal.tenantId(), accountId, limit);
    }

    @GetMapping("/reconciliation/verify")
    @Operation(summary = "Verify global zero-sum accounting and per-account cached balance integrity")
    public ReconciliationReportResponse verifyReconciliation(
            @AuthenticationPrincipal TenantPrincipal principal
    ) {
        return reconciliationService.verifyTenantLedger(principal.tenantId());
    }
}
