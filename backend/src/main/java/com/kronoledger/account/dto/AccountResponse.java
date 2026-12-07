package com.kronoledger.account.dto;

import com.kronoledger.account.AccountEntity;
import com.kronoledger.account.AccountStatus;
import com.kronoledger.account.AccountType;
import java.time.Instant;
import java.util.UUID;

public record AccountResponse(
        UUID id,
        String externalRef,
        String name,
        AccountType accountType,
        String currency,
        long balanceMinor,
        boolean allowNegative,
        AccountStatus status,
        Instant createdAt,
        Instant updatedAt
) {
    public static AccountResponse from(AccountEntity entity) {
        return new AccountResponse(
                entity.getId(),
                entity.getExternalRef(),
                entity.getName(),
                entity.getAccountType(),
                entity.getCurrency(),
                entity.getBalanceMinor(),
                entity.isAllowNegative(),
                entity.getStatus(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }
}
