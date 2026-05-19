package com.revolut.transfer.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable record of a completed transfer.
 * Append-only — never mutate or delete.
 */
public final class Transaction {

    public enum Status { COMPLETED, FAILED, REVERSED }

    private final String id;
    private final String idempotencyKey;
    private final String fromAccountId;
    private final String toAccountId;
    private final Money debitedAmount;   // amount debited from source (in source currency)
    private final Money creditedAmount;  // amount credited to destination (in dest currency)
    private final double fxRate;         // 1 unit of source currency = fxRate units of dest currency
    private final Status status;
    private final Instant createdAt;
    private final String failureReason;

    private Transaction(Builder builder) {
        this.id = builder.id;
        this.idempotencyKey = builder.idempotencyKey;
        this.fromAccountId = builder.fromAccountId;
        this.toAccountId = builder.toAccountId;
        this.debitedAmount = builder.debitedAmount;
        this.creditedAmount = builder.creditedAmount;
        this.fxRate = builder.fxRate;
        this.status = builder.status;
        this.createdAt = builder.createdAt;
        this.failureReason = builder.failureReason;
    }

    public static Builder builder() { return new Builder(); }

    public String getId() { return id; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getFromAccountId() { return fromAccountId; }
    public String getToAccountId() { return toAccountId; }
    public Money getDebitedAmount() { return debitedAmount; }
    public Money getCreditedAmount() { return creditedAmount; }
    public double getFxRate() { return fxRate; }
    public Status getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public String getFailureReason() { return failureReason; }

    @Override
    public String toString() {
        return "Transaction{id='" + id + "', from='" + fromAccountId + "', to='" + toAccountId
                + "', debited=" + debitedAmount + ", credited=" + creditedAmount
                + ", status=" + status + "}";
    }

    public static class Builder {
        private String id = UUID.randomUUID().toString();
        private String idempotencyKey;
        private String fromAccountId;
        private String toAccountId;
        private Money debitedAmount;
        private Money creditedAmount;
        private double fxRate = 1.0;
        private Status status = Status.COMPLETED;
        private Instant createdAt = Instant.now();
        private String failureReason;

        public Builder id(String id) { this.id = id; return this; }
        public Builder idempotencyKey(String key) { this.idempotencyKey = key; return this; }
        public Builder fromAccountId(String id) { this.fromAccountId = id; return this; }
        public Builder toAccountId(String id) { this.toAccountId = id; return this; }
        public Builder debitedAmount(Money amount) { this.debitedAmount = amount; return this; }
        public Builder creditedAmount(Money amount) { this.creditedAmount = amount; return this; }
        public Builder fxRate(double rate) { this.fxRate = rate; return this; }
        public Builder status(Status status) { this.status = status; return this; }
        public Builder createdAt(Instant instant) { this.createdAt = instant; return this; }
        public Builder failureReason(String reason) { this.failureReason = reason; return this; }
        public Transaction build() { return new Transaction(this); }
    }
}