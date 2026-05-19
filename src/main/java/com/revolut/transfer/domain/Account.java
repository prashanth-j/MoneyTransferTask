package com.revolut.transfer.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Account aggregate root.
 *
 * Balance mutation is protected by optimistic locking (version field).
 * In production this maps to a DB row with a version column —
 * the repository does: UPDATE accounts SET balance=?, version=version+1
 *                       WHERE id=? AND version=?
 * and retries on StaleStateException.
 */
public class Account {

    private final String id;
    private final String ownerId;
    private final String currency;
    private Money balance;
    private long version;  // optimistic lock token

    // Constructor for new accounts
    public Account(String ownerId, String currency) {
        this(UUID.randomUUID().toString(), ownerId, currency, Money.of("0.00", currency), 0L);
    }

    // Constructor for reconstitution from persistence
    public Account(String id, String ownerId, String currency, Money balance, long version) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(balance, "balance");
        if (!balance.getCurrency().equals(currency.toUpperCase())) {
            throw new IllegalArgumentException("Balance currency must match account currency");
        }
        this.id = id;
        this.ownerId = ownerId;
        this.currency = currency.toUpperCase();
        this.balance = balance;
        this.version = version;
    }

    /**
     * Debit the account. Returns the new balance.
     * Throws if insufficient funds.
     */
    public Money debit(Money amount) {
        if (!amount.getCurrency().equals(this.currency)) {
            throw new IllegalArgumentException(
                    "Cannot debit " + amount.getCurrency() + " from " + this.currency + " account");
        }
        if (!this.balance.isGreaterThanOrEqual(amount)) {
            throw new InsufficientFundsException(id, balance, amount);
        }
        this.balance = this.balance.subtract(amount);
        this.version++;
        return this.balance;
    }

    /**
     * Credit the account. Returns the new balance.
     */
    public Money credit(Money amount) {
        if (!amount.getCurrency().equals(this.currency)) {
            throw new IllegalArgumentException(
                    "Cannot credit " + amount.getCurrency() + " into " + this.currency + " account");
        }
        this.balance = this.balance.add(amount);
        this.version++;
        return this.balance;
    }

    public String getId() { return id; }
    public String getOwnerId() { return ownerId; }
    public String getCurrency() { return currency; }
    public Money getBalance() { return balance; }
    public long getVersion() { return version; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Account)) return false;
        return id.equals(((Account) o).id);
    }

    @Override
    public int hashCode() { return id.hashCode(); }

    @Override
    public String toString() {
        return "Account{id='" + id + "', currency='" + currency + "', balance=" + balance + ", version=" + version + "}";
    }
}