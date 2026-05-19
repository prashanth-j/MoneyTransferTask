package com.revolut.transfer.exception;

import com.revolut.transfer.domain.Transaction;

public class DuplicateTransferException extends RuntimeException {
    private final Transaction existing;

    public DuplicateTransferException(Transaction existing) {
        super("Duplicate transfer detected for idempotency key: " + existing.getIdempotencyKey());
        this.existing = existing;
    }

    public Transaction getExistingTransaction() { return existing; }
}