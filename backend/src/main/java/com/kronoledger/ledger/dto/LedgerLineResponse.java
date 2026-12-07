package com.kronoledger.ledger.dto;

import com.kronoledger.ledger.EntryDirection;
import java.time.Instant;
import java.util.UUID;

public record LedgerLineResponse(
        UUID id,
        UUID journalEntryId,
        UUID accountId,
        EntryDirection direction,
        long amountMinor,
        long balanceAfterMinor,
        Instant createdAt
) {}
