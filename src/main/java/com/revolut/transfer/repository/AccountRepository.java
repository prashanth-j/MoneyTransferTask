package com.revolut.transfer.repository;

import com.revolut.transfer.domain.Account;
import com.revolut.transfer.exception.AccountNotFoundException;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory account store simulating optimistic locking.
 *
 * In production this would be a DB repository with:
 *   UPDATE accounts SET balance = ?, version = version + 1
 *   WHERE id = ? AND version = ?
 * throwing OptimisticLockException when 0 rows are updated.
 */
public class AccountRepository {

    private final ConcurrentHashMap<String, Account> store = new ConcurrentHashMap<>();

    public Account save(Account account) {
        store.put(account.getId(), account);
        return account;
    }

    /**
     * Optimistic-lock save: only succeeds if the stored version matches expectedVersion.
     * Simulates DB-level CAS (compare-and-set).
     */
    public synchronized Account saveWithOptimisticLock(Account account, long expectedVersion) {
        Account stored = store.get(account.getId());
        if (stored == null) throw new AccountNotFoundException(account.getId());

        if (stored.getVersion() != expectedVersion) {
            throw new OptimisticLockException(
                    "Account " + account.getId() + " was modified concurrently. " +
                            "Expected version " + expectedVersion + " but found " + stored.getVersion());
        }
        store.put(account.getId(), account);
        return account;
    }

    public Account findById(String id) {
        Account account = store.get(id);
        if (account == null) throw new AccountNotFoundException(id);
        return account;
    }

    public Optional<Account> findByIdOptional(String id) {
        return Optional.ofNullable(store.get(id));
    }

    public List<Account> findAll() {
        return List.copyOf(store.values());
    }

    public static class OptimisticLockException extends RuntimeException {
        public OptimisticLockException(String message) { super(message); }
    }
}