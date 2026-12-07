package com.kronoledger.ledger;

import com.kronoledger.account.AccountStatus;
import com.kronoledger.common.error.DomainException;
import com.kronoledger.idempotency.IdempotencyService;
import com.kronoledger.idempotency.RequestHasher;
import com.kronoledger.ledger.dto.JournalEntryResponse;
import com.kronoledger.ledger.dto.LedgerLineResponse;
import com.kronoledger.ledger.dto.ReversalRequest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Posts immutable compensating reversal entries for posted transfers.
 * Acquires account row locks in ascending UUID order before verifying reversal state so
 * concurrent reversal requests cannot double-reverse the same journal entry.
 */
@Service
public class ReversalService {

    private static final int MAX_REFERENCE_LENGTH = 120;

    private final JdbcClient jdbcClient;
    private final IdempotencyService idempotencyService;
    private final RequestHasher requestHasher;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public ReversalService(
            JdbcClient jdbcClient,
            IdempotencyService idempotencyService,
            RequestHasher requestHasher,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.jdbcClient = jdbcClient;
        this.idempotencyService = idempotencyService;
        this.requestHasher = requestHasher;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    @Transactional
    public TransferService.TransferExecutionResult reverseEntry(
            UUID tenantId,
            UUID originalEntryId,
            String rawIdempotencyKey,
            ReversalRequest request
    ) {
        String idempotencyKey = idempotencyService.normalizeKey(rawIdempotencyKey);
        String reason = (request == null || request.reason() == null) ? "" : request.reason().trim();
        String requestHash = requestHasher.hashCanonical(
                new CanonicalReversalFingerprint(originalEntryId, reason),
                Map.of()
        );

        Optional<JournalEntryResponse> replayed = idempotencyService.acquireOrReplay(
                tenantId,
                idempotencyKey,
                "POST:/api/v1/transfers/" + originalEntryId + "/reverse",
                requestHash,
                JournalEntryResponse.class
        );
        if (replayed.isPresent()) {
            meterRegistry.counter("krono.idempotency.hits").increment();
            return new TransferService.TransferExecutionResult(replayed.get(), true);
        }

        OriginalEntry original = jdbcClient.sql("""
                SELECT id, reference, entry_type, currency
                FROM journal_entries
                WHERE tenant_id = :tenantId AND id = :entryId
                """)
                .param("tenantId", tenantId)
                .param("entryId", originalEntryId)
                .query((rs, rowNum) -> new OriginalEntry(
                        rs.getObject("id", UUID.class),
                        rs.getString("reference"),
                        EntryType.valueOf(rs.getString("entry_type")),
                        rs.getString("currency").trim()
                ))
                .optional()
                .orElseThrow(() -> new DomainException.ResourceNotFound("Journal entry not found: " + originalEntryId));

        if (original.entryType() == EntryType.REVERSAL) {
            throw new DomainException.InvalidTransfer("Cannot reverse an entry that is already a REVERSAL");
        }

        List<OriginalLine> originalLines = jdbcClient.sql("""
                SELECT account_id, direction, amount_minor
                FROM ledger_lines
                WHERE journal_entry_id = :entryId
                """)
                .param("entryId", originalEntryId)
                .query((rs, rowNum) -> new OriginalLine(
                        rs.getObject("account_id", UUID.class),
                        EntryDirection.valueOf(rs.getString("direction")),
                        rs.getLong("amount_minor")
                ))
                .list();

        if (originalLines.size() != 2) {
            throw new DomainException.InvalidTransfer("Only standard 2-line entries can be reversed");
        }

        OriginalLine origDebit = originalLines.stream()
                .filter(l -> l.direction() == EntryDirection.DEBIT)
                .findFirst()
                .orElseThrow();
        OriginalLine origCredit = originalLines.stream()
                .filter(l -> l.direction() == EntryDirection.CREDIT)
                .findFirst()
                .orElseThrow();

        // Lock accounts in deterministic ascending UUID order before checking reversal state.
        List<LockedAccount> locked = jdbcClient.sql("""
                SELECT id, external_ref, balance_minor, allow_negative, status
                FROM accounts
                WHERE tenant_id = :tenantId AND id IN (:firstId, :secondId)
                ORDER BY id ASC
                FOR UPDATE
                """)
                .param("tenantId", tenantId)
                .param("firstId", origDebit.accountId())
                .param("secondId", origCredit.accountId())
                .query((rs, rowNum) -> new LockedAccount(
                        rs.getObject("id", UUID.class),
                        rs.getString("external_ref"),
                        rs.getLong("balance_minor"),
                        rs.getBoolean("allow_negative"),
                        AccountStatus.valueOf(rs.getString("status"))
                ))
                .list();

        if (locked.size() != 2) {
            throw new DomainException.ResourceNotFound("One or both accounts were not found for this tenant");
        }

        Boolean alreadyReversed = jdbcClient.sql(
                "SELECT EXISTS(SELECT 1 FROM journal_entries WHERE reverses_entry_id = :entryId)"
        )
                .param("entryId", originalEntryId)
                .query(Boolean.class)
                .single();
        if (Boolean.TRUE.equals(alreadyReversed)) {
            throw new DomainException.DuplicateResource("Journal entry has already been reversed: " + originalEntryId);
        }

        LockedAccount newDebitAccount = locked.stream()
                .filter(a -> a.id().equals(origCredit.accountId()))
                .findFirst()
                .orElseThrow();
        LockedAccount newCreditAccount = locked.stream()
                .filter(a -> a.id().equals(origDebit.accountId()))
                .findFirst()
                .orElseThrow();

        if (newDebitAccount.status() != AccountStatus.ACTIVE || newCreditAccount.status() != AccountStatus.ACTIVE) {
            throw new DomainException.AccountInactive("Both accounts must be ACTIVE to post a reversal");
        }

        long amountMinor = origDebit.amountMinor();
        if (!newDebitAccount.allowNegative() && newDebitAccount.balanceMinor() < amountMinor) {
            throw new DomainException.InsufficientFunds(
                    "Insufficient funds on account " + newDebitAccount.externalRef() + " to reverse entry"
            );
        }

        Instant nowInstant = Instant.now();
        OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);
        UUID reversalId = UUID.randomUUID();
        UUID debitLineId = UUID.randomUUID();
        UUID creditLineId = UUID.randomUUID();
        long debitAfter;
        long creditAfter;
        try {
            debitAfter = Math.subtractExact(newDebitAccount.balanceMinor(), amountMinor);
            creditAfter = Math.addExact(newCreditAccount.balanceMinor(), amountMinor);
        } catch (ArithmeticException ex) {
            throw new DomainException.InvalidTransfer("Reversal amount causes balance overflow");
        }
        String reversalReference = buildReversalReference(original.reference());
        String description = reason.isBlank() ? "Reversal of " + original.reference() : reason;

        try {
            jdbcClient.sql("""
                    INSERT INTO journal_entries (
                        id, tenant_id, reference, entry_type, currency, description, reverses_entry_id, metadata, created_at
                    )
                    VALUES (
                        :id, :tenantId, :reference, 'REVERSAL', :currency, :description, :reversesId, CAST(:metadata AS jsonb), :now
                    )
                    """)
                    .param("id", reversalId)
                    .param("tenantId", tenantId)
                    .param("reference", reversalReference)
                    .param("currency", original.currency())
                    .param("description", description)
                    .param("reversesId", originalEntryId)
                    .param("metadata", objectMapper.writeValueAsString(Map.of("reversesEntryId", originalEntryId.toString())))
                    .param("now", now)
                    .update();
        } catch (DataIntegrityViolationException ex) {
            throw new DomainException.DuplicateResource("Journal entry has already been reversed: " + originalEntryId);
        }

        jdbcClient.sql("""
                INSERT INTO ledger_lines (
                    id, journal_entry_id, account_id, direction, amount_minor, balance_after_minor, created_at
                )
                VALUES (:id, :entryId, :accountId, 'DEBIT', :amountMinor, :balanceAfter, :now)
                """)
                .param("id", debitLineId)
                .param("entryId", reversalId)
                .param("accountId", newDebitAccount.id())
                .param("amountMinor", amountMinor)
                .param("balanceAfter", debitAfter)
                .param("now", now)
                .update();

        jdbcClient.sql("""
                INSERT INTO ledger_lines (
                    id, journal_entry_id, account_id, direction, amount_minor, balance_after_minor, created_at
                )
                VALUES (:id, :entryId, :accountId, 'CREDIT', :amountMinor, :balanceAfter, :now)
                """)
                .param("id", creditLineId)
                .param("entryId", reversalId)
                .param("accountId", newCreditAccount.id())
                .param("amountMinor", amountMinor)
                .param("balanceAfter", creditAfter)
                .param("now", now)
                .update();

        jdbcClient.sql("UPDATE accounts SET balance_minor = :bal, version = version + 1, updated_at = :now WHERE id = :id")
                .param("bal", debitAfter)
                .param("now", now)
                .param("id", newDebitAccount.id())
                .update();

        jdbcClient.sql("UPDATE accounts SET balance_minor = :bal, version = version + 1, updated_at = :now WHERE id = :id")
                .param("bal", creditAfter)
                .param("now", now)
                .param("id", newCreditAccount.id())
                .update();

        List<LedgerLineResponse> lines = List.of(
                new LedgerLineResponse(debitLineId, reversalId, newDebitAccount.id(), EntryDirection.DEBIT, amountMinor, debitAfter, nowInstant),
                new LedgerLineResponse(creditLineId, reversalId, newCreditAccount.id(), EntryDirection.CREDIT, amountMinor, creditAfter, nowInstant)
        );
        JournalEntryResponse response = new JournalEntryResponse(
                reversalId,
                reversalReference,
                EntryType.REVERSAL,
                original.currency(),
                description,
                originalEntryId,
                nowInstant,
                lines
        );

        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("eventType", "transfer.reversed");
        outboxPayload.put("journalEntryId", reversalId);
        outboxPayload.put("reversesEntryId", originalEntryId);
        outboxPayload.put("amountMinor", amountMinor);
        outboxPayload.put("currency", original.currency());
        outboxPayload.put("occurredAt", nowInstant.toString());

        jdbcClient.sql("""
                INSERT INTO outbox_events (
                    id, tenant_id, aggregate_type, aggregate_id, event_type, payload, status, available_at, created_at
                )
                VALUES (
                    :id, :tenantId, 'JOURNAL_ENTRY', :aggregateId, 'transfer.reversed', CAST(:payload AS jsonb), 'PENDING', :now, :now
                )
                """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("aggregateId", reversalId)
                .param("payload", objectMapper.writeValueAsString(outboxPayload))
                .param("now", now)
                .update();

        idempotencyService.markCompleted(tenantId, idempotencyKey, 201, response);
        meterRegistry.counter("krono.transfers.reversed", "currency", original.currency()).increment();

        return new TransferService.TransferExecutionResult(response, false);
    }

    private static String buildReversalReference(String originalReference) {
        String prefixed = "REV-" + originalReference;
        return prefixed.length() <= MAX_REFERENCE_LENGTH
                ? prefixed
                : prefixed.substring(0, MAX_REFERENCE_LENGTH);
    }

    private record CanonicalReversalFingerprint(UUID originalEntryId, String reason) {}
    private record OriginalEntry(UUID id, String reference, EntryType entryType, String currency) {}
    private record OriginalLine(UUID accountId, EntryDirection direction, long amountMinor) {}
    private record LockedAccount(UUID id, String externalRef, long balanceMinor, boolean allowNegative, AccountStatus status) {}
}
