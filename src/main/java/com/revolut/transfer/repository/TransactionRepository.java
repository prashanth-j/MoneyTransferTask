package com.revolut.transfer.repository;

import com.revolut.transfer.domain.Transaction;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Append-only transaction ledger.
 * In production: backed by an immutable events table (no UPDATE, no DELETE).
 */
public class TransactionRepository {

    private final ConcurrentHashMap<String, Transaction> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Transaction> byIdempotencyKey = new ConcurrentHashMap<>();

    public Transaction save(Transaction transaction) {
        byId.put(transaction.getId(), transaction);
        if (transaction.getIdempotencyKey() != null) {
            byIdempotencyKey.put(transaction.getIdempotencyKey(), transaction);
        }
        return transaction;
    }

    public Optional<Transaction> findByIdempotencyKey(String key) {
        return Optional.ofNullable(byIdempotencyKey.get(key));
    }

    public Optional<Transaction> findById(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    public List<Transaction> findByAccountId(String accountId) {
        return byId.values().stream()
                .filter(t -> accountId.equals(t.getFromAccountId()) || accountId.equals(t.getToAccountId()))
                .sorted((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()))
                .collect(Collectors.toList());
    }
}