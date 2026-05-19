package com.revolut.transfer.domain;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Account")
class AccountTest {

    private Account account;

    @BeforeEach
    void setUp() {
        account = new Account("owner-1", "GBP");
        account.credit(Money.of("100.00", "GBP"));
    }

    @Nested
    @DisplayName("credit")
    class Credit {
        @Test void increasesBalance() {
            account.credit(Money.of("50.00", "GBP"));
            assertEquals(Money.of("150.00", "GBP"), account.getBalance());
        }

        @Test void incrementsVersion() {
            long versionBefore = account.getVersion();
            account.credit(Money.of("10.00", "GBP"));
            assertEquals(versionBefore + 1, account.getVersion());
        }

        @Test void rejectsCurrencyMismatch() {
            assertThrows(IllegalArgumentException.class,
                    () -> account.credit(Money.of("10.00", "USD")));
        }
    }

    @Nested
    @DisplayName("debit")
    class Debit {
        @Test void decreasesBalance() {
            account.debit(Money.of("40.00", "GBP"));
            assertEquals(Money.of("60.00", "GBP"), account.getBalance());
        }

        @Test void allowsDebitOfExactBalance() {
            assertDoesNotThrow(() -> account.debit(Money.of("100.00", "GBP")));
            assertEquals(Money.of("0.00", "GBP"), account.getBalance());
        }

        @Test void throwsInsufficientFundsWhenBalanceTooLow() {
            InsufficientFundsException ex = assertThrows(
                    InsufficientFundsException.class,
                    () -> account.debit(Money.of("100.01", "GBP")));
            assertEquals(account.getId(), ex.getAccountId());
        }

        @Test void incrementsVersion() {
            long versionBefore = account.getVersion();
            account.debit(Money.of("10.00", "GBP"));
            assertEquals(versionBefore + 1, account.getVersion());
        }

        @Test void rejectsCurrencyMismatch() {
            assertThrows(IllegalArgumentException.class,
                    () -> account.debit(Money.of("10.00", "USD")));
        }
    }
}