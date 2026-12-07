package com.kronoledger.account.dto;

import com.kronoledger.account.AccountStatus;
import jakarta.validation.constraints.NotNull;

public record UpdateAccountStatusRequest(
        @NotNull AccountStatus status
) {}
