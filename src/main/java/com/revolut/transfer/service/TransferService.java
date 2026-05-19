package com.revolut.transfer.service;

import com.revolut.transfer.domain.Account;
import com.revolut.transfer.domain.Money;
import com.revolut.transfer.domain.Transaction;
import com.revolut.transfer.exception.DuplicateTransferException;
import com.revolut.transfer.repository.AccountRepository;
import com.revolut.transfer.repository.AccountRepository.OptimisticLockException;
import com.revolut.transfer.repository.TransactionRepository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * TransferService — core business logic.
 *
 * Distributed-safe design:
 *
 *  1. IDEMPOTENCY  — callers supply an idempotency key; duplicate requests return
 *                    the original transaction instead of double-debiting.
 *
 *  2. DEADLOCK PREVENTION — when locking two accounts, always acquire the lock
 *                    on the account with the lexicographically smaller ID first.
 *                    This guarantees a consistent lock ordering across all threads.
 *
 *  3. OPTIMISTIC LOCKING — debit/credit are written back with the version seen at
 *                    read time. A concurrent modification causes OptimisticLockException
 *                    which we retry up to MAX_RETRIES times.
 *
 *  4. ATOMICITY — we debit first, then credit. If the credit fails we log a
 *                    CRITICAL alert and record a FAILED transaction for manual
 *                    reconciliation. In production: use a saga / outbox pattern
 *                    with a compensating transaction.
 */
public class TransferService {

    private static final Logger log = Logger.getLogger(TransferService.class.getName());
    private static final int MAX_RETRIES = 3;

    private final AccountRepository accountRepo;
    private final TransactionRepository transactionRepo;
    private final FxService fxService;

    public TransferService(AccountRepository accountRepo,
                           TransactionRepository transactionRepo,
                           FxService fxService) {
        this.accountRepo = accountRepo;
        this.transactionRepo = transactionRepo;
        this.fxService = fxService;
    }

    /**
     * Execute a transfer with full distributed safety guarantees.
     * Returns the recorded Transaction.
     */
    public Transaction transfer(TransferRequest request) {
        // ── 1. Idempotency check ───────────────────────────────────────────────
        if (request.getIdempotencyKey() != null) {
            Optional<Transaction> existing = transactionRepo.findByIdempotencyKey(request.getIdempotencyKey());
            if (existing.isPresent()) {
                log.info("Duplicate request for idempotency key " + request.getIdempotencyKey() + " — returning existing transaction");
                throw new DuplicateTransferException(existing.get());
            }
        }

        // ── 2. Optimistic-lock retry loop ─────────────────────────────────────
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return executeTransfer(request);
            } catch (OptimisticLockException e) {
                if (attempt == MAX_RETRIES) {
                    throw new TransferFailedException("Transfer failed after " + MAX_RETRIES +
                            " attempts due to concurrent modification", e);
                }
                log.warning("Optimistic lock conflict on attempt " + attempt + ", retrying...");
            }
        }
        throw new TransferFailedException("Unreachable");
    }

    private Transaction executeTransfer(TransferRequest request) {
        // ── 3. Load accounts ──────────────────────────────────────────────────
        Account from = accountRepo.findById(request.getFromAccountId());
        Account to = accountRepo.findById(request.getToAccountId());

        // ── 4. Determine FX ───────────────────────────────────────────────────
        Money debitAmount = Money.of(request.getAmount(), request.getCurrency());

        if (!from.getCurrency().equals(request.getCurrency())) {
            throw new IllegalArgumentException(
                    "Request currency " + request.getCurrency() +
                            " does not match source account currency " + from.getCurrency());
        }

        BigDecimal convertedAmount = fxService.convert(
                request.getAmount(), from.getCurrency(), to.getCurrency());
        Money creditAmount = Money.of(convertedAmount, to.getCurrency());

        double fxRate = creditAmount.getAmount()
                .divide(debitAmount.getAmount(), 6, java.math.RoundingMode.HALF_EVEN)
                .doubleValue();

        // ── 5. Lock in consistent order (deadlock prevention) ─────────────────
        String firstLockId  = from.getId().compareTo(to.getId()) < 0 ? from.getId() : to.getId();
        String secondLockId = from.getId().compareTo(to.getId()) < 0 ? to.getId() : from.getId();

        Object lock1 = getLock(firstLockId);
        Object lock2 = getLock(secondLockId);

        synchronized (lock1) {
            synchronized (lock2) {
                // Re-read inside lock (fresh state for version check)
                Account freshFrom = accountRepo.findById(from.getId());
                Account freshTo   = accountRepo.findById(to.getId());

                long fromVersionBeforeDebit = freshFrom.getVersion();
                long toVersionBeforeCredit  = freshTo.getVersion();

                // ── 6. Debit ──────────────────────────────────────────────────
                freshFrom.debit(debitAmount);  // throws InsufficientFundsException if balance too low
                accountRepo.saveWithOptimisticLock(freshFrom, fromVersionBeforeDebit);

                // ── 7. Credit ─────────────────────────────────────────────────
                // If this fails after debit succeeded, we have a critical inconsistency.
                // Real systems use an outbox/saga to guarantee eventual consistency.
                try {
                    freshTo.credit(creditAmount);
                    accountRepo.saveWithOptimisticLock(freshTo, toVersionBeforeCredit);
                } catch (Exception e) {
                    log.severe("CRITICAL: Debit succeeded but credit failed for key=" +
                            request.getIdempotencyKey() + ". Manual reconciliation required.");
                    Transaction failed = Transaction.builder()
                            .idempotencyKey(request.getIdempotencyKey())
                            .fromAccountId(from.getId())
                            .toAccountId(to.getId())
                            .debitedAmount(debitAmount)
                            .creditedAmount(creditAmount)
                            .fxRate(fxRate)
                            .status(Transaction.Status.FAILED)
                            .failureReason("Credit failed after debit: " + e.getMessage())
                            .build();
                    transactionRepo.save(failed);
                    throw new TransferFailedException("Credit failed after successful debit", e);
                }

                // ── 8. Record transaction ────────────────────────────────────
                Transaction tx = Transaction.builder()
                        .idempotencyKey(request.getIdempotencyKey())
                        .fromAccountId(from.getId())
                        .toAccountId(to.getId())
                        .debitedAmount(debitAmount)
                        .creditedAmount(creditAmount)
                        .fxRate(fxRate)
                        .status(Transaction.Status.COMPLETED)
                        .build();

                return transactionRepo.save(tx);
            }
        }
    }

    public List<Transaction> getTransactionHistory(String accountId) {
        accountRepo.findById(accountId); // validates account exists
        return transactionRepo.findByAccountId(accountId);
    }

    // Intern lock objects per account ID for fine-grained locking
    private final java.util.concurrent.ConcurrentHashMap<String, Object> locks =
            new java.util.concurrent.ConcurrentHashMap<>();

    private Object getLock(String accountId) {
        return locks.computeIfAbsent(accountId, k -> new Object());
    }

    public static class TransferFailedException extends RuntimeException {
        public TransferFailedException(String message) { super(message); }
        public TransferFailedException(String message, Throwable cause) { super(message, cause); }
    }
}