package com.revolut.transfer.integration;

import com.revolut.transfer.domain.Account;
import com.revolut.transfer.domain.Money;
import com.revolut.transfer.repository.AccountRepository;
import com.revolut.transfer.repository.TransactionRepository;
import com.revolut.transfer.service.FxService;
import com.revolut.transfer.service.TransferRequest;
import com.revolut.transfer.service.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency tests — the most important tests for a FinTech interview.
 * These verify correctness under race conditions:
 *  - No lost updates
 *  - No negative balances
 *  - No deadlocks
 *  - Correct final balance (conservation of money)
 */
@DisplayName("Concurrency integration tests")
class ConcurrencyTest {

    private AccountRepository accountRepo;
    private TransactionRepository transactionRepo;
    private TransferService transferService;

    private Account alice;
    private Account bob;

    @BeforeEach
    void setUp() {
        accountRepo = new AccountRepository();
        transactionRepo = new TransactionRepository();
        transferService = new TransferService(accountRepo, transactionRepo, new FxService());

        alice = new Account("alice", "GBP");
        alice.credit(Money.of("10000.00", "GBP"));
        accountRepo.save(alice);

        bob = new Account("bob", "GBP");
        bob.credit(Money.of("10000.00", "GBP"));
        accountRepo.save(bob);
    }

    @Test
    @DisplayName("100 concurrent transfers preserve total balance (money is not created or destroyed)")
    void concurrentTransfersPreserveTotalBalance() throws InterruptedException {
        int threads = 20;
        int transfersPerThread = 5;
        BigDecimal amountEach = new BigDecimal("10.00");

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger failures = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    startGate.await();
                    for (int j = 0; j < transfersPerThread; j++) {
                        // Alternate direction to stress bidirectional locking
                        boolean aliceToB = (threadId + j) % 2 == 0;
                        try {
                            transferService.transfer(TransferRequest.builder()
                                    .fromAccountId(aliceToB ? alice.getId() : bob.getId())
                                    .toAccountId(aliceToB ? bob.getId() : alice.getId())
                                    .amount(amountEach.toPlainString())
                                    .currency("GBP")
                                    .build());
                        } catch (Exception e) {
                            failures.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        startGate.countDown(); // release all threads simultaneously
        assertTrue(done.await(10, TimeUnit.SECONDS), "Test timed out — possible deadlock");
        executor.shutdown();

        Money aliceBalance = accountRepo.findById(alice.getId()).getBalance();
        Money bobBalance = accountRepo.findById(bob.getId()).getBalance();
        BigDecimal totalBalance = aliceBalance.getAmount().add(bobBalance.getAmount());

        System.out.println("Alice: " + aliceBalance + ", Bob: " + bobBalance +
                ", Total: " + totalBalance + ", Errors: " + failures.get());

        // Money is conserved — total must always equal the initial sum
        assertEquals(new BigDecimal("20000.00"), totalBalance,
                "Total money must be conserved across concurrent transfers");

        // No negative balances
        assertTrue(aliceBalance.getAmount().compareTo(BigDecimal.ZERO) >= 0, "Alice balance negative!");
        assertTrue(bobBalance.getAmount().compareTo(BigDecimal.ZERO) >= 0, "Bob balance negative!");
    }

    @Test
    @DisplayName("concurrent transfers from single account never produce negative balance")
    void concurrentDebitsNeverGoNegative() throws InterruptedException {
        Account sender = new Account("sender", "GBP");
        sender.credit(Money.of("1000.00", "GBP"));
        accountRepo.save(sender);

        Account receiver = new Account("receiver", "GBP");
        accountRepo.save(receiver);

        int threads = 50;
        // Each of 50 threads tries to transfer 100 — only 10 should succeed
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger failedInsufficientFunds = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    startGate.await();
                    transferService.transfer(TransferRequest.builder()
                            .fromAccountId(sender.getId())
                            .toAccountId(receiver.getId())
                            .amount("100.00")
                            .currency("GBP")
                            .build());
                    succeeded.incrementAndGet();
                } catch (com.revolut.transfer.domain.InsufficientFundsException e) {
                    failedInsufficientFunds.incrementAndGet();
                } catch (Exception e) {
                    // other errors
                } finally {
                    done.countDown();
                }
            });
        }

        startGate.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS), "Possible deadlock");
        executor.shutdown();

        Money senderBalance = accountRepo.findById(sender.getId()).getBalance();
        Money receiverBalance = accountRepo.findById(receiver.getId()).getBalance();

        System.out.println("Succeeded: " + succeeded.get() + ", InsufficientFunds: " +
                failedInsufficientFunds.get() + ", Sender: " + senderBalance + ", Receiver: " + receiverBalance);

        // Balance MUST NOT be negative
        assertTrue(senderBalance.getAmount().compareTo(BigDecimal.ZERO) >= 0,
                "Sender balance went negative: " + senderBalance);

        // Exactly 10 transfers should succeed (1000 / 100)
        assertEquals(10, succeeded.get(), "Exactly 10 of 50 transfers should succeed");

        // Money is conserved
        assertEquals(new BigDecimal("1000.00"),
                senderBalance.getAmount().add(receiverBalance.getAmount()),
                "Money was created or destroyed");
    }

    @Test
    @DisplayName("no deadlock with concurrent bidirectional transfers (A→B and B→A simultaneously)")
    void noBidirectionalDeadlock() throws InterruptedException {
        int threads = 30;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Exception> errors = new CopyOnWriteArrayList<>();

        for (int i = 0; i < threads; i++) {
            final boolean direction = i % 2 == 0;
            executor.submit(() -> {
                try {
                    startGate.await();
                    transferService.transfer(TransferRequest.builder()
                            .fromAccountId(direction ? alice.getId() : bob.getId())
                            .toAccountId(direction ? bob.getId() : alice.getId())
                            .amount("1.00")
                            .currency("GBP")
                            .build());
                } catch (com.revolut.transfer.domain.InsufficientFundsException ignored) {
                    // acceptable — not a deadlock
                } catch (Exception e) {
                    errors.add(e);
                } finally {
                    done.countDown();
                }
            });
        }

        startGate.countDown();
        boolean completed = done.await(5, TimeUnit.SECONDS);

        executor.shutdownNow();
        assertTrue(completed, "DEADLOCK DETECTED — threads did not complete within 5 seconds");
        assertTrue(errors.isEmpty(), "Unexpected errors: " + errors);
    }
}