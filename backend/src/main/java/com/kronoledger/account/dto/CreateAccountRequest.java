package com.kronoledger.account.dto;

import com.kronoledger.account.AccountType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateAccountRequest(
        @NotBlank @Size(max = 100) String externalRef,
        @NotBlank @Size(max = 120) String name,
        @NotNull AccountType accountType,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$", message = "Currency must be a 3-letter uppercase ISO-4217 code") String currency,
        boolean allowNegative
) {}
