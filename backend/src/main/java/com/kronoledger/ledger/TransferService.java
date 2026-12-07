package com.kronoledger.ledger;

import com.kronoledger.account.AccountStatus;
import com.kronoledger.common.error.DomainException;
import com.kronoledger.idempotency.IdempotencyService;
import com.kronoledger.idempotency.RequestHasher;
import com.kronoledger.ledger.dto.JournalEntryResponse;
import com.kronoledger.ledger.dto.LedgerLineResponse;
import com.kronoledger.ledger.dto.TransferRequest;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Executes atomic double-entry transfers inside a single PostgreSQL transaction.
 * Locks accounts in ascending UUID order to eliminate circular wait deadlocks and writes
 * the ledger lines, balance updates, idempotency response, and outbox event atomically.
 */
@Service
public class TransferService {

    private final JdbcClient jdbcClient;
    private final IdempotencyService idempotencyService;
    private final RequestHasher requestHasher;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    public TransferService(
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

    public record TransferExecutionResult(JournalEntryResponse entry, boolean replayed) {}

    @Transactional
    public TransferExecutionResult executeTransfer(UUID tenantId, String rawIdempotencyKey, TransferRequest request) {
        String idempotencyKey = idempotencyService.normalizeKey(rawIdempotencyKey);
        Money money = Money.of(request.amountMinor(), request.currency());

        if (request.sourceAccountId().equals(request.destinationAccountId())) {
            throw new DomainException.InvalidTransfer("Source and destination accounts must be different");
        }

        CanonicalTransferFingerprint fingerprint = new CanonicalTransferFingerprint(
                request.sourceAccountId(),
                request.destinationAccountId(),
                money.amountMinor(),
                money.currency(),
                request.reference().trim(),
                request.description() == null ? "" : request.description().trim()
        );
        String requestHash = requestHasher.hashCanonical(fingerprint, request.metadata());

        Optional<JournalEntryResponse> replayed = idempotencyService.acquireOrReplay(
                tenantId,
                idempotencyKey,
                "POST:/api/v1/transfers",
                requestHash,
                JournalEntryResponse.class
        );
        if (replayed.isPresent()) {
            meterRegistry.counter("krono.idempotency.hits").increment();
            return new TransferExecutionResult(replayed.get(), true);
        }

        // Acquire PostgreSQL row locks in deterministic ascending UUID order to guarantee zero deadlocks.
        List<LockedAccount> locked = jdbcClient.sql("""
                SELECT id, external_ref, currency, balance_minor, allow_negative, status
                FROM accounts
                WHERE tenant_id = :tenantId AND id IN (:firstId, :secondId)
                ORDER BY id ASC
                FOR UPDATE
                """)
                .param("tenantId", tenantId)
                .param("firstId", request.sourceAccountId())
                .param("secondId", request.destinationAccountId())
                .query((rs, rowNum) -> new LockedAccount(
                        rs.getObject("id", UUID.class),
                        rs.getString("external_ref"),
                        rs.getString("currency").trim(),
                        rs.getLong("balance_minor"),
                        rs.getBoolean("allow_negative"),
                        AccountStatus.valueOf(rs.getString("status"))
                ))
                .list();

        if (locked.size() != 2) {
            throw new DomainException.ResourceNotFound("One or both accounts were not found for this tenant");
        }

        LockedAccount source = locked.stream()
                .filter(a -> a.id().equals(request.sourceAccountId()))
                .findFirst()
                .orElseThrow();
        LockedAccount destination = locked.stream()
                .filter(a -> a.id().equals(request.destinationAccountId()))
                .findFirst()
                .orElseThrow();

        if (source.status() != AccountStatus.ACTIVE || destination.status() != AccountStatus.ACTIVE) {
            throw new DomainException.AccountInactive("Both source and destination accounts must be ACTIVE");
        }
        if (!source.currency().equals(money.currency()) || !destination.currency().equals(money.currency())) {
            throw new DomainException.CurrencyMismatch(
                    "Account currencies must match transfer currency " + money.currency()
            );
        }
        if (!source.allowNegative() && source.balanceMinor() < money.amountMinor()) {
            throw new DomainException.InsufficientFunds(
                    "Insufficient funds on source account " + source.externalRef()
            );
        }

        Instant nowInstant = Instant.now();
        OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);
        UUID entryId = UUID.randomUUID();
        UUID debitLineId = UUID.randomUUID();
        UUID creditLineId = UUID.randomUUID();

        long sourceAfter;
        long destAfter;
        try {
            sourceAfter = Math.subtractExact(source.balanceMinor(), money.amountMinor());
            destAfter = Math.addExact(destination.balanceMinor(), money.amountMinor());
        } catch (ArithmeticException ex) {
            throw new DomainException.InvalidTransfer("Transfer amount causes balance overflow");
        }
        String metadataJson = objectMapper.writeValueAsString(
                request.metadata() == null ? Map.of() : request.metadata()
        );

        jdbcClient.sql("""
                INSERT INTO journal_entries (
                    id, tenant_id, reference, entry_type, currency, description, metadata, created_at
                )
                VALUES (
                    :id, :tenantId, :reference, 'TRANSFER', :currency, :description, CAST(:metadata AS jsonb), :now
                )
                """)
                .param("id", entryId)
                .param("tenantId", tenantId)
                .param("reference", request.reference().trim())
                .param("currency", money.currency())
                .param("description", request.description())
                .param("metadata", metadataJson)
                .param("now", now)
                .update();

        jdbcClient.sql("""
                INSERT INTO ledger_lines (
                    id, journal_entry_id, account_id, direction, amount_minor, balance_after_minor, created_at
                )
                VALUES (:id, :entryId, :accountId, :direction, :amountMinor, :balanceAfter, :now)
                """)
                .param("id", debitLineId)
                .param("entryId", entryId)
                .param("accountId", source.id())
                .param("direction", EntryDirection.DEBIT.name())
                .param("amountMinor", money.amountMinor())
                .param("balanceAfter", sourceAfter)
                .param("now", now)
                .update();

        jdbcClient.sql("""
                INSERT INTO ledger_lines (
                    id, journal_entry_id, account_id, direction, amount_minor, balance_after_minor, created_at
                )
                VALUES (:id, :entryId, :accountId, :direction, :amountMinor, :balanceAfter, :now)
                """)
                .param("id", creditLineId)
                .param("entryId", entryId)
                .param("accountId", destination.id())
                .param("direction", EntryDirection.CREDIT.name())
                .param("amountMinor", money.amountMinor())
                .param("balanceAfter", destAfter)
                .param("now", now)
                .update();

        jdbcClient.sql("""
                UPDATE accounts
                SET balance_minor = :balanceAfter, version = version + 1, updated_at = :now
                WHERE id = :accountId
                """)
                .param("balanceAfter", sourceAfter)
                .param("now", now)
                .param("accountId", source.id())
                .update();

        jdbcClient.sql("""
                UPDATE accounts
                SET balance_minor = :balanceAfter, version = version + 1, updated_at = :now
                WHERE id = :accountId
                """)
                .param("balanceAfter", destAfter)
                .param("now", now)
                .param("accountId", destination.id())
                .update();

        List<LedgerLineResponse> lines = List.of(
                new LedgerLineResponse(debitLineId, entryId, source.id(), EntryDirection.DEBIT, money.amountMinor(), sourceAfter, nowInstant),
                new LedgerLineResponse(creditLineId, entryId, destination.id(), EntryDirection.CREDIT, money.amountMinor(), destAfter, nowInstant)
        );
        JournalEntryResponse response = new JournalEntryResponse(
                entryId,
                request.reference().trim(),
                EntryType.TRANSFER,
                money.currency(),
                request.description(),
                null,
                nowInstant,
                lines
        );

        Map<String, Object> outboxPayload = new LinkedHashMap<>();
        outboxPayload.put("eventType", "transfer.completed");
        outboxPayload.put("journalEntryId", entryId);
        outboxPayload.put("reference", request.reference().trim());
        outboxPayload.put("sourceAccountId", source.id());
        outboxPayload.put("destinationAccountId", destination.id());
        outboxPayload.put("amountMinor", money.amountMinor());
        outboxPayload.put("currency", money.currency());
        outboxPayload.put("occurredAt", nowInstant.toString());

        jdbcClient.sql("""
                INSERT INTO outbox_events (
                    id, tenant_id, aggregate_type, aggregate_id, event_type, payload, status, available_at, created_at
                )
                VALUES (
                    :id, :tenantId, 'JOURNAL_ENTRY', :aggregateId, 'transfer.completed', CAST(:payload AS jsonb), 'PENDING', :now, :now
                )
                """)
                .param("id", UUID.randomUUID())
                .param("tenantId", tenantId)
                .param("aggregateId", entryId)
                .param("payload", objectMapper.writeValueAsString(outboxPayload))
                .param("now", now)
                .update();

        idempotencyService.markCompleted(tenantId, idempotencyKey, 201, response);
        meterRegistry.counter("krono.transfers.completed", "currency", money.currency()).increment();

        return new TransferExecutionResult(response, false);
    }

    @Transactional(readOnly = true)
    public JournalEntryResponse getJournalEntry(UUID tenantId, UUID entryId) {
        JournalEntryRow entry = jdbcClient.sql("""
                SELECT id, reference, entry_type, currency, description, reverses_entry_id, created_at
                FROM journal_entries
                WHERE tenant_id = :tenantId AND id = :entryId
                """)
                .param("tenantId", tenantId)
                .param("entryId", entryId)
                .query((rs, rowNum) -> new JournalEntryRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("reference"),
                        EntryType.valueOf(rs.getString("entry_type")),
                        rs.getString("currency").trim(),
                        rs.getString("description"),
                        rs.getObject("reverses_entry_id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()
                ))
                .optional()
                .orElseThrow(() -> new DomainException.ResourceNotFound("Journal entry not found: " + entryId));

        List<LedgerLineResponse> lines = jdbcClient.sql("""
                SELECT id, journal_entry_id, account_id, direction, amount_minor, balance_after_minor, created_at
                FROM ledger_lines
                WHERE journal_entry_id = :entryId
                ORDER BY direction DESC, created_at ASC
                """)
                .param("entryId", entryId)
                .query((rs, rowNum) -> new LedgerLineResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("journal_entry_id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        EntryDirection.valueOf(rs.getString("direction")),
                        rs.getLong("amount_minor"),
                        rs.getLong("balance_after_minor"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()
                ))
                .list();

        return new JournalEntryResponse(
                entry.id(),
                entry.reference(),
                entry.entryType(),
                entry.currency(),
                entry.description(),
                entry.reversesEntryId(),
                entry.createdAt(),
                lines
        );
    }

    @Transactional(readOnly = true)
    public List<LedgerLineResponse> getAccountLedger(UUID tenantId, UUID accountId, int limit) {
        int safeLimit = Math.clamp(limit, 1, 200);
        Boolean exists = jdbcClient.sql("SELECT EXISTS(SELECT 1 FROM accounts WHERE tenant_id = :tenantId AND id = :accountId)")
                .param("tenantId", tenantId)
                .param("accountId", accountId)
                .query(Boolean.class)
                .single();
        if (!Boolean.TRUE.equals(exists)) {
            throw new DomainException.ResourceNotFound("Account not found: " + accountId);
        }

        return jdbcClient.sql("""
                SELECT id, journal_entry_id, account_id, direction, amount_minor, balance_after_minor, created_at
                FROM ledger_lines
                WHERE account_id = :accountId
                ORDER BY created_at DESC, id DESC
                LIMIT :limit
                """)
                .param("accountId", accountId)
                .param("limit", safeLimit)
                .query((rs, rowNum) -> new LedgerLineResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("journal_entry_id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        EntryDirection.valueOf(rs.getString("direction")),
                        rs.getLong("amount_minor"),
                        rs.getLong("balance_after_minor"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()
                ))
                .list();
    }

    private record CanonicalTransferFingerprint(
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amountMinor,
            String currency,
            String reference,
            String description
    ) {}

    private record LockedAccount(
            UUID id,
            String externalRef,
            String currency,
            long balanceMinor,
            boolean allowNegative,
            AccountStatus status
    ) {}

    private record JournalEntryRow(
            UUID id,
            String reference,
            EntryType entryType,
            String currency,
            String description,
            UUID reversesEntryId,
            Instant createdAt
    ) {}
}
