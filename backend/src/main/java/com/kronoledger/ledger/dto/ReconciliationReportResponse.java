package com.kronoledger.ledger.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReconciliationReportResponse(
        boolean balanced,
        long totalDebitsMinor,
        long totalCreditsMinor,
        long globalAccountBalanceSumMinor,
        long totalDriftMinor,
        int accountsChecked,
        List<AccountDrift> accountDrifts,
        Instant verifiedAt
) {
    public record AccountDrift(
            UUID accountId,
            String externalRef,
            long cachedBalanceMinor,
            long computedBalanceMinor,
            long driftMinor
    ) {}
}
