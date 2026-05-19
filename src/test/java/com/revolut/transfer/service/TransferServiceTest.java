package com.revolut.transfer.service;

import com.revolut.transfer.domain.Account;
import com.revolut.transfer.domain.Money;
import com.revolut.transfer.domain.Transaction;
import com.revolut.transfer.exception.AccountNotFoundException;
import com.revolut.transfer.exception.DuplicateTransferException;
import com.revolut.transfer.domain.InsufficientFundsException;
import com.revolut.transfer.repository.AccountRepository;
import com.revolut.transfer.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("TransferService")
class TransferServiceTest {

    private AccountRepository accountRepo;
    private TransactionRepository transactionRepo;
    private FxService fxService;
    private TransferService transferService;

    private Account alice;
    private Account bob;

    @BeforeEach
    void setUp() {
        accountRepo = new AccountRepository();
        transactionRepo = new TransactionRepository();
        fxService = new FxService();

        transferService = new TransferService(accountRepo, transactionRepo, fxService);

        alice = new Account("alice", "GBP");
        alice.credit(Money.of("500.00", "GBP"));
        accountRepo.save(alice);

        bob = new Account("bob", "GBP");
        accountRepo.save(bob);
    }

    @Nested
    @DisplayName("happy path")
    class HappyPath {
        @Test
        @DisplayName("debits sender and credits receiver")
        void debitsAndCredits() {
            TransferRequest req = TransferRequest.builder()
                    .fromAccountId(alice.getId())
                    .toAccountId(bob.getId())
                    .amount("100.00")
                    .currency("GBP")
                    .build();

            transferService.transfer(req);

            assertEquals(Money.of("400.00", "GBP"), accountRepo.findById(alice.getId()).getBalance());
            assertEquals(Money.of("100.00", "GBP"), accountRepo.findById(bob.getId()).getBalance());
        }

        @Test
        @DisplayName("records a COMPLETED transaction")
        void recordsTransaction() {
            TransferRequest req = TransferRequest.builder()
                    .idempotencyKey("tx-001")
                    .fromAccountId(alice.getId())
                    .toAccountId(bob.getId())
                    .amount("50.00")
                    .currency("GBP")
                    .build();

            Transaction tx = transferService.transfer(req);

            assertEquals(Transaction.Status.COMPLETED, tx.getStatus());
            assertEquals(alice.getId(), tx.getFromAccountId());
            assertEquals(bob.getId(), tx.getToAccountId());
            assertEquals(Money.of("50.00", "GBP"), tx.getDebitedAmount());
        }

        @Test
        @DisplayName("handles cross-currency transfer with FX conversion")
        void crossCurrencyTransfer() {
            Account usdAccount = new Account("carol", "USD");
            accountRepo.save(usdAccount);

            TransferRequest req = TransferRequest.builder()
                    .fromAccountId(alice.getId())
                    .toAccountId(usdAccount.getId())
                    .amount("100.00")
                    .currency("GBP")
                    .build();

            transferService.transfer(req);

            // GBP/USD rate is 1.27
            assertEquals(Money.of("127.00", "USD"), accountRepo.findById(usdAccount.getId()).getBalance());
            assertEquals(Money.of("400.00", "GBP"), accountRepo.findById(alice.getId()).getBalance());
        }

        @Test
        @DisplayName("returns transaction history for account")
        void returnsHistory() {
            for (int i = 0; i < 3; i++) {
                transferService.transfer(TransferRequest.builder()
                        .fromAccountId(alice.getId())
                        .toAccountId(bob.getId())
                        .amount("10.00")
                        .currency("GBP")
                        .build());
            }

            List<Transaction> history = transferService.getTransactionHistory(alice.getId());
            assertEquals(3, history.size());
        }
    }

    @Nested
    @DisplayName("validation")
    class Validation {
        @Test
        @DisplayName("rejects transfer to self")
        void rejectsSelfTransfer() {
            assertThrows(IllegalArgumentException.class, () ->
                    TransferRequest.builder()
                            .fromAccountId(alice.getId())
                            .toAccountId(alice.getId())
                            .amount("10.00")
                            .currency("GBP")
                            .build());
        }

        @Test
        @DisplayName("rejects zero amount")
        void rejectsZeroAmount() {
            assertThrows(IllegalArgumentException.class, () ->
                    TransferRequest.builder()
                            .fromAccountId(alice.getId())
                            .toAccountId(bob.getId())
                            .amount("0.00")
                            .currency("GBP")
                            .build());
        }

        @Test
        @DisplayName("rejects transfer when insufficient funds")
        void rejectsInsufficientFunds() {
            TransferRequest req = TransferRequest.builder()
                    .fromAccountId(alice.getId())
                    .toAccountId(bob.getId())
                    .amount("500.01")
                    .currency("GBP")
                    .build();

            assertThrows(InsufficientFundsException.class, () -> transferService.transfer(req));
        }

        @Test
        @DisplayName("rejects transfer from unknown account")
        void rejectsUnknownAccount() {
            TransferRequest req = TransferRequest.builder()
                    .fromAccountId("ghost-account")
                    .toAccountId(bob.getId())
                    .amount("10.00")
                    .currency("GBP")
                    .build();

            assertThrows(AccountNotFoundException.class, () -> transferService.transfer(req));
        }

        @Test
        @DisplayName("rejects mismatched request currency vs source account")
        void rejectsCurrencyMismatch() {
            TransferRequest req = TransferRequest.builder()
                    .fromAccountId(alice.getId())  // alice has GBP
                    .toAccountId(bob.getId())
                    .amount("10.00")
                    .currency("USD")              // but requesting USD debit
                    .build();

            assertThrows(IllegalArgumentException.class, () -> transferService.transfer(req));
        }
    }

    @Nested
    @DisplayName("idempotency")
    class Idempotency {
        @Test
        @DisplayName("duplicate request with same key throws DuplicateTransferException")
        void duplicateRequestReturnsSameTransaction() {
            TransferRequest req = TransferRequest.builder()
                    .idempotencyKey("idem-key-42")
                    .fromAccountId(alice.getId())
                    .toAccountId(bob.getId())
                    .amount("10.00")
                    .currency("GBP")
                    .build();

            Transaction first = transferService.transfer(req);

            DuplicateTransferException ex = assertThrows(DuplicateTransferException.class,
                    () -> transferService.transfer(req));

            assertEquals(first.getId(), ex.getExistingTransaction().getId());
        }

        @Test
        @DisplayName("duplicate does NOT double-debit the sender")
        void duplicateDoesNotDoubleDebit() {
            TransferRequest req = TransferRequest.builder()
                    .idempotencyKey("idem-key-43")
                    .fromAccountId(alice.getId())
                    .toAccountId(bob.getId())
                    .amount("100.00")
                    .currency("GBP")
                    .build();

            transferService.transfer(req);
            assertThrows(DuplicateTransferException.class, () -> transferService.transfer(req));

            // Alice should only be debited once
            assertEquals(Money.of("400.00", "GBP"), accountRepo.findById(alice.getId()).getBalance());
        }
    }
}