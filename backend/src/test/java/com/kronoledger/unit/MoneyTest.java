package com.kronoledger.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.kronoledger.common.error.DomainException;
import com.kronoledger.ledger.Money;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void acceptsPositiveMinorAmountAndIsoCurrency() {
        Money money = Money.of(10_050L, "SEK");
        assertThat(money.amountMinor()).isEqualTo(10_050L);
        assertThat(money.currency()).isEqualTo("SEK");
    }

    @Test
    void rejectsZeroNegativeOrInvalidCurrency() {
        assertThatThrownBy(() -> Money.of(0L, "SEK"))
                .isInstanceOf(DomainException.InvalidTransfer.class);
        assertThatThrownBy(() -> Money.of(-500L, "SEK"))
                .isInstanceOf(DomainException.InvalidTransfer.class);
        assertThatThrownBy(() -> Money.of(100L, "sek"))
                .isInstanceOf(DomainException.InvalidTransfer.class);
    }
}
