package com.kronoledger.ledger.dto;

import com.kronoledger.ledger.EntryType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record JournalEntryResponse(
        UUID id,
        String reference,
        EntryType entryType,
        String currency,
        String description,
        UUID reversesEntryId,
        Instant createdAt,
        List<LedgerLineResponse> lines
) {}
