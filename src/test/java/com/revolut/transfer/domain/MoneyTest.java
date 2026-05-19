package com.revolut.transfer.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Money")
class MoneyTest {

    @Nested
    @DisplayName("creation")
    class Creation {
        @Test void createsWithValidArguments() {
            Money m = Money.of("10.50", "GBP");
            assertEquals(new BigDecimal("10.50"), m.getAmount());
            assertEquals("GBP", m.getCurrency());
        }

        @Test void normalisesToUpperCaseCurrency() {
            assertEquals("USD", Money.of("1.00", "usd").getCurrency());
        }

        @Test void roundsToTwoDecimalPlaces() {
            Money m = Money.of(new BigDecimal("10.555"), "GBP");
            assertEquals(new BigDecimal("10.56"), m.getAmount());
        }

        @Test void rejectsNegativeAmount() {
            assertThrows(IllegalArgumentException.class, () -> Money.of("-0.01", "GBP"));
        }

        @Test void rejectsNullCurrency() {
            assertThrows(IllegalArgumentException.class, () -> Money.of("1.00", null));
        }

        @Test void allowsZero() {
            assertDoesNotThrow(() -> Money.of("0.00", "GBP"));
        }
    }

    @Nested
    @DisplayName("arithmetic")
    class Arithmetic {
        @Test void addsMoneyOfSameCurrency() {
            Money result = Money.of("10.00", "GBP").add(Money.of("5.50", "GBP"));
            assertEquals(Money.of("15.50", "GBP"), result);
        }

        @Test void subtractsMoneyOfSameCurrency() {
            Money result = Money.of("10.00", "GBP").subtract(Money.of("3.00", "GBP"));
            assertEquals(Money.of("7.00", "GBP"), result);
        }

        @Test void throwsOnCurrencyMismatchForAdd() {
            assertThrows(IllegalArgumentException.class,
                    () -> Money.of("10.00", "GBP").add(Money.of("10.00", "USD")));
        }

        @Test void throwsWhenSubtractProducesNegative() {
            assertThrows(IllegalArgumentException.class,
                    () -> Money.of("5.00", "GBP").subtract(Money.of("10.00", "GBP")));
        }
    }

    @Nested
    @DisplayName("equality")
    class Equality {
        @Test void equalityIgnoresTrailingZeros() {
            assertEquals(Money.of("10.00", "GBP"), Money.of("10.0", "GBP"));
        }

        @Test void inequalityOnDifferentCurrency() {
            assertNotEquals(Money.of("10.00", "GBP"), Money.of("10.00", "USD"));
        }
    }
}