package com.revolut.transfer.service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Command object for initiating a transfer.
 * idempotencyKey ensures exactly-once semantics across retries.
 */
public final class TransferRequest {

    private final String idempotencyKey;
    private final String fromAccountId;
    private final String toAccountId;
    private final BigDecimal amount;
    private final String currency;

    private TransferRequest(Builder builder) {
        this.idempotencyKey = builder.idempotencyKey;
        this.fromAccountId = Objects.requireNonNull(builder.fromAccountId, "fromAccountId");
        this.toAccountId = Objects.requireNonNull(builder.toAccountId, "toAccountId");
        this.amount = Objects.requireNonNull(builder.amount, "amount");
        this.currency = Objects.requireNonNull(builder.currency, "currency").toUpperCase();

        if (amount.compareTo(BigDecimal.ZERO) <= 0)
            throw new IllegalArgumentException("Amount must be positive");
        if (fromAccountId.equals(toAccountId))
            throw new IllegalArgumentException("Cannot transfer to the same account");
    }

    public static Builder builder() { return new Builder(); }

    public String getIdempotencyKey() { return idempotencyKey; }
    public String getFromAccountId() { return fromAccountId; }
    public String getToAccountId() { return toAccountId; }
    public BigDecimal getAmount() { return amount; }
    public String getCurrency() { return currency; }

    public static class Builder {
        private String idempotencyKey = UUID.randomUUID().toString();
        private String fromAccountId;
        private String toAccountId;
        private BigDecimal amount;
        private String currency;

        public Builder idempotencyKey(String key) { this.idempotencyKey = key; return this; }
        public Builder fromAccountId(String id) { this.fromAccountId = id; return this; }
        public Builder toAccountId(String id) { this.toAccountId = id; return this; }
        public Builder amount(BigDecimal amount) { this.amount = amount; return this; }
        public Builder amount(String amount) { this.amount = new BigDecimal(amount); return this; }
        public Builder currency(String currency) { this.currency = currency; return this; }
        public TransferRequest build() { return new TransferRequest(this); }
    }
}