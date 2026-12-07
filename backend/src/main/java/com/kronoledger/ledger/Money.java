package com.kronoledger.ledger;

import com.kronoledger.common.error.DomainException;
import java.util.regex.Pattern;

public record Money(long amountMinor, String currency) {

    private static final Pattern ISO_CURRENCY = Pattern.compile("^[A-Z]{3}$");

    public Money {
        if (amountMinor <= 0) {
            throw new DomainException.InvalidTransfer("Transfer amountMinor must be strictly positive");
        }
        if (currency == null || !ISO_CURRENCY.matcher(currency.trim()).matches()) {
            throw new DomainException.InvalidTransfer("Currency must be a 3-letter uppercase ISO-4217 code");
        }
        currency = currency.trim();
    }

    public static Money of(long amountMinor, String currency) {
        return new Money(amountMinor, currency);
    }
}
