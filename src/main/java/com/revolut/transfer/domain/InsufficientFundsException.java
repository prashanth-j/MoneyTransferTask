package com.revolut.transfer.domain;

// ── InsufficientFundsException ────────────────────────────────────────────────

public class InsufficientFundsException extends RuntimeException {
    private final String accountId;
    private final Money available;
    private final Money requested;

    public InsufficientFundsException(String accountId, Money available, Money requested) {
        super("Account " + accountId + " has " + available + " but " + requested + " was requested");
        this.accountId = accountId;
        this.available = available;
        this.requested = requested;
    }

    public String getAccountId() { return accountId; }
    public Money getAvailable() { return available; }
    public Money getRequested() { return requested; }
}