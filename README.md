# MoneyTransferTask

A study project that models the **core of a money-transfer service** — the kind of thing a bank or payments company runs in production. It demonstrates the patterns required to move money safely in a distributed, multi-threaded environment:

- exact-decimal money arithmetic (no `double`)
- immutable value objects
- optimistic concurrency control (versioned writes)
- idempotency (safe retries)
- deadlock-free multi-account locking
- resilient external-service calls (cache + stale fallback + circuit breaker)
- append-only audit trail

This document records what each class is for, how it behaves in a distributed environment, and how it would be hardened for real production use.

---

## Table of contents

1. [Project layout](#project-layout)
2. [Class reference](#class-reference)
   - [Domain](#domain)
     - [`Money`](#money)
     - [`Account`](#account)
     - [`Transaction`](#transaction)
     - [`InsufficientFundsException`](#insufficientfundsexception)
   - [Repository](#repository)
     - [`AccountRepository`](#accountrepository)
     - [`TransactionRepository`](#transactionrepository)
   - [Service](#service)
     - [`FxService`](#fxservice)
     - [`TransferRequest`](#transferrequest)
     - [`TransferService`](#transferservice)
   - [Exceptions](#exceptions)
     - [`AccountNotFoundException`](#accountnotfoundexception)
     - [`DuplicateTransferException`](#duplicatetransferexception)
3. [Cross-cutting requirements](#cross-cutting-requirements)
4. [End-to-end flow](#end-to-end-flow)
5. [Production hardening checklist](#production-hardening-checklist)

---

## Project layout

```
src/main/java/com/revolut/transfer/
├── domain/         # Pure business types (value objects + aggregates)
│   ├── Money.java
│   ├── Account.java
│   ├── Transaction.java
│   └── InsufficientFundsException.java
├── exception/      # Cross-cutting exceptions
│   ├── AccountNotFoundException.java
│   └── DuplicateTransferException.java
├── repository/     # Persistence + concurrency detection
│   ├── AccountRepository.java
│   └── TransactionRepository.java
└── service/        # Business logic + orchestration
    ├── FxService.java
    ├── TransferRequest.java
    └── TransferService.java
```

---

## Class reference

### Domain

#### `Money`

**Requirement classification:** *Correctness — exact-decimal arithmetic, immutability.*

A value object representing an amount paired with a currency.

- Backed by `BigDecimal`, not `double`/`float` — eliminates IEEE-754 rounding errors.
- Immutable: `final` class, `final` fields, no setters. `add` and `subtract` return new `Money` instances.
- Always normalized to 2 decimal places using `RoundingMode.HALF_EVEN` (banker's rounding).
- Validates: non-null amount, non-blank currency, no negative amounts.
- Currency-aware: `add`/`subtract`/comparisons throw on currency mismatch.
- Private constructor + `Money.of(...)` factory methods.

**Use in a distributed environment**

- **Safe to share across threads** — fully immutable, no synchronization needed.
- Safe to serialize across services (JSON/Protobuf) — no hidden state.
- Same-currency rule prevents undetected category errors when payloads cross service boundaries.

**Improvements for production**

- Replace `String currency` with `java.util.Currency` (ISO-4217 enforcement) or a custom `Currency` value object that knows its own minor-unit precision (JPY = 0 dp, BHD = 3 dp). The hardcoded `scale(2)` is wrong for JPY or BHD.
- Allow negative amounts where business calls for them (refund deltas, account adjustments) — current "no negative" rule is too strict for accounting models that net debits/credits.
- Add a `multiply(BigDecimal factor)` method for fees and FX maths so callers don't reach for `getAmount()`.
- Implement `Comparable<Money>` once same-currency is verified.

---

#### `Account`

**Requirement classification:** *Aggregate root — owns balance invariants and the optimistic-lock token.*

Represents a customer's account: id, owner, currency, balance, version.

- `id`, `ownerId`, `currency` are `final` — never change after creation.
- `balance` and `version` are mutable; mutation is funnelled through `debit` / `credit`.
- Every `debit` / `credit` bumps `version` by 1 (the optimistic-lock token).
- `debit` enforces same-currency + sufficient funds (`InsufficientFundsException`).
- `credit` enforces same-currency.
- Two constructors: one for new accounts (generates UUID, zero balance) and one for reconstitution from storage.
- `equals` / `hashCode` use `id` only — identity, not state.

**Use in a distributed environment**

- The `version` field is the foundation of optimistic concurrency: a stale write can be rejected by the repository even when two nodes update simultaneously.
- The aggregate is **not** thread-safe by itself — `balance` and `version` are mutable. `TransferService` is responsible for serialising access (lock + version check).
- Because `Money` is immutable, balance updates are atomic at the field level (reference assignment), but read-modify-write of `balance` plus `version` requires external coordination.

**Improvements for production**

- Make the class effectively immutable: each `debit`/`credit` returns a new `Account` with updated balance + incremented version. Removes shared-mutable-state hazards.
- Add `currency` as a typed enum/value object (see `Money` improvements).
- Support an account status (`ACTIVE`, `FROZEN`, `CLOSED`) — debit/credit should refuse on non-`ACTIVE` accounts.
- Emit **domain events** (`AccountDebited`, `AccountCredited`) so other systems (notifications, reporting, fraud) can react without polling.
- Track `lastModifiedAt` alongside `version` for diagnostics.

---

#### `Transaction`

**Requirement classification:** *Append-only audit record — immutable history of every transfer.*

The receipt of a single transfer (completed, failed, or reversed).

- Immutable `final` class, all fields `final`, Builder pattern for construction.
- Stores both `debitedAmount` (source currency) and `creditedAmount` (destination currency) — removes FX ambiguity.
- Records `fxRate`, `status`, `createdAt`, optional `idempotencyKey`, optional `failureReason`.
- Status enum: `COMPLETED`, `FAILED`, `REVERSED`.

**Use in a distributed environment**

- Idempotency key on the transaction is the primary mechanism for **exactly-once semantics** across retried requests.
- The append-only contract is critical: writes never compete because each row is a new unique id. No locking needed on the write path.
- `Transaction` records form the source of truth for **reconciliation** — when an in-flight failure occurs, the FAILED record is what enables reverse-out.

**Improvements for production**

- Switch `fxRate` from `double` to `BigDecimal` — `double` reintroduces the rounding hazard that `Money` exists to avoid.
- Add a `correlationId` / `causationId` for distributed tracing across microservices.
- Capture `requestedBy` (user id), `channel` (web/mobile/api), and `clientIp` for fraud/audit.
- Persist as an **event** in an event-sourced ledger rather than a row that can be deleted. Use an outbox table to publish to Kafka/Kinesis for downstream consumers.
- Add explicit lifecycle states (`PENDING`, `IN_FLIGHT`, `COMPLETED`, `FAILED`, `REVERSED`) — current model jumps straight to `COMPLETED`, which doesn't model true saga-style flows where a transfer can be in progress.

---

#### `InsufficientFundsException`

**Requirement classification:** *Business-rule violation — debit larger than balance.*

Thrown by `Account.debit` when the account cannot cover the requested amount. Carries the account id, current balance, and attempted amount for diagnostics.

**Use in a distributed environment**

- Acts as a domain-level "no" signal. It is **not** retriable — repeating the same transfer won't succeed.
- A caller (API/HTTP layer) typically maps this to `HTTP 422 Unprocessable Entity`, not 5xx.

**Improvements for production**

- Include a stable, machine-readable error code (e.g. `INSUFFICIENT_FUNDS`) so clients can branch without parsing messages.
- Localise the human-readable message at the API boundary, not in the exception.

---

### Repository

#### `AccountRepository`

**Requirement classification:** *Storage + optimistic-concurrency enforcement.*

In-memory account store keyed by id; simulates a relational table with a `version` column.

- `save` — unconditional put. Used for new accounts.
- `saveWithOptimisticLock(account, expectedVersion)` — **synchronized** compare-and-set. If the stored version differs, throws `OptimisticLockException`.
- `findById` (throws if missing) vs `findByIdOptional` (returns `Optional`).
- `findAll` returns a defensive copy via `List.copyOf`.

**Use in a distributed environment**

- Optimistic locking is the mechanism that prevents lost updates when multiple processes update the same account concurrently.
- The `synchronized` modifier on `saveWithOptimisticLock` is here only because the in-memory simulation does a 2-step check-then-write that a real DB would do atomically with a single `UPDATE ... WHERE version=?`.
- In a distributed deployment, the *DB* is the synchronization point — JVM-level locks like `synchronized` only protect within one node and become irrelevant.

**Improvements for production**

- Replace with a JDBC/JPA-backed repository against Postgres/MySQL. The SQL pattern is shown in the class javadoc.
- Use a connection pool (HikariCP) and run all reads/writes inside a transaction.
- Add a secondary index on `ownerId` for `findByOwnerId` queries.
- Cache hot accounts in Redis with a short TTL, but always validate the version on write.
- Add metrics: optimistic-lock conflict rate, query latency histogram.

---

#### `TransactionRepository`

**Requirement classification:** *Append-only ledger + idempotency index.*

Stores transactions and supports lookup by id, idempotency key, and account.

- Two `ConcurrentHashMap` indexes: `byId` and `byIdempotencyKey` (the secondary index is the idempotency guard).
- `save` is unconditional (append-only — no version check needed).
- `findByAccountId` filters by either source or destination, sorted descending by `createdAt`.

**Use in a distributed environment**

- The `findByIdempotencyKey` lookup is what makes the whole system safe for client retries — it is the contract that turns "at-least-once" client behaviour into "exactly-once" server behaviour.
- No locking required on save: each transaction has a unique id, so concurrent writes don't collide.

**Improvements for production**

- Replace with a SQL table with `idempotency_key` as a `UNIQUE` constraint — the database enforces uniqueness; the application doesn't have to.
- Add composite indexes for `findByAccountId` (`(from_account_id, created_at)` and `(to_account_id, created_at)`) so the "statement" query scales.
- Partition by `created_at` (monthly) for retention policies and faster scans.
- Stream every new transaction to Kafka via the outbox pattern so downstream services (notifications, reporting, fraud) get a reliable feed.
- Add tombstone-free retention (transactions never delete; they can be marked `REVERSED` via a new compensating transaction).

---

### Service

#### `FxService`

**Requirement classification:** *Resilient integration with an external dependency.*

Looks up currency conversion rates. Layered defenses: cache → circuit breaker → stale-rate fallback.

- 5-minute TTL cache (`CacheEntry` with timestamp).
- Circuit breaker: opens after `FAILURE_THRESHOLD = 3` consecutive failures, stays open `CIRCUIT_BREAKER_TIMEOUT = 30s`, then half-opens for a probe.
- Stale-rate fallback: when the provider fails (or breaker is open), serve the last known rate and log loudly.
- `fetchFromProvider` is `protected` so tests can override; current implementation is a hardcoded map.
- `seedCache` is package-private — a test backdoor.
- Concurrency primitives: `volatile` for breaker state reads, `synchronized` on `recordFailure` / `resetCircuitBreaker` for read-modify-write.

**Use in a distributed environment**

- The circuit breaker is what stops a single failing upstream from cascading into a service outage — without it, every transfer would block on TCP timeouts and thread pools would saturate.
- The cache is **per-node** here; in a fleet of N transfer-service instances, each maintains its own cache, leading to N times the load on the FX provider and inconsistent rates within the same window.
- Stale-rate fallback embodies a deliberate consistency-vs-availability trade: the service stays up at the cost of using a slightly old rate.

**Improvements for production**

- Move the cache to **Redis** so all nodes share a single rate and load on the provider is bounded.
- Replace the homegrown circuit breaker with **Resilience4j** (or Hystrix-style libraries) — they provide proper half-open probe semantics, configurable sliding-window failure rates, bulkheads, and metrics out of the box.
- Use `BigDecimal` for the FX rate to avoid `double` precision loss when multiplied by an amount.
- Track rate freshness on each `Transaction` (a `rateAgeMs` field) so reconciliation can detect transfers priced on stale data.
- Implement **rate quoting**: lock a quoted rate for N seconds and require the caller to reference the quote id when initiating the transfer. Removes the "rate changed during request" race.

---

#### `TransferRequest`

**Requirement classification:** *Input command object — validated, immutable.*

Immutable command DTO for `TransferService.transfer`.

- Builder pattern; auto-generates an `idempotencyKey` UUID if not supplied.
- Validates: positive amount, distinct source/destination, non-null mandatory fields.
- Currency upper-cased on construction.

**Use in a distributed environment**

- Carrying `idempotencyKey` on the request itself is what allows the API and client to coordinate exactly-once retries.
- Immutability + final fields make it safe to log, serialize, and pass between threads.

**Improvements for production**

- Reject `idempotencyKey` longer than, say, 64 chars (defends storage and indexes).
- Validate that `currency` is a known ISO-4217 code at the boundary, not deeper in the stack.
- Add an `expiresAt` / `requestedAt` field — older requests should be rejected to bound idempotency-store retention.

---

#### `TransferService`

**Requirement classification:** *Orchestrator — combines idempotency, locking, optimistic concurrency, and atomicity.*

The brain of the system. Public method `transfer(TransferRequest)` returns the recorded `Transaction`.

The class comment defines four pillars:

1. **Idempotency** — pre-check on `idempotencyKey`; if a matching `Transaction` exists, throw `DuplicateTransferException` carrying the original.
2. **Deadlock prevention** — when locking two accounts, always acquire them in lexicographic id order. Both threads always agree on the order → no deadlock.
3. **Optimistic locking** — record `version` per account before the change, use `saveWithOptimisticLock`. On conflict, retry up to `MAX_RETRIES = 3` times.
4. **Atomicity** — debit first, then credit. On credit failure, log severe and save a `FAILED` transaction for reconciliation.

Internal mechanics:
- Per-account lock objects interned in a `ConcurrentHashMap<String, Object>` via `computeIfAbsent` — fine-grained locks, not a global mutex.
- Nested `synchronized` on the two locks; inside, re-reads the accounts (fresh versions).
- Uses `FxService.convert` to compute the credit amount; derives `fxRate` from the two `Money` values.

**Use in a distributed environment**

- The JVM-level locks (`synchronized` on lock objects) only protect a **single node**. In a real cluster, two requests for the same account routed to two different pods can both pass through their local locks simultaneously.
- The **only true safety net** in that case is the optimistic-lock version check on the database. The local locks just reduce conflicts on the same node; the DB enforces correctness across the cluster.
- The "debit then credit" sequence is **not atomic** without a transaction or a saga — the in-memory implementation papers over this with a FAILED-transaction log. In a distributed system this is precisely where money goes missing.

**Improvements for production**

- **Wrap the debit + credit + transaction-save in a single database transaction.** That eliminates the entire atomicity gap when both accounts live in the same DB.
- For cross-database or cross-service transfers, use the **outbox + saga pattern**: write a `TransferInitiated` event in the same transaction as the debit; a worker reads the outbox and performs the credit (with retries + compensating credit on the source if it cannot eventually succeed).
- Replace `synchronized` blocks with **row-level pessimistic locks (`SELECT ... FOR UPDATE`)** — works across nodes, integrates with the DB transaction.
- Use **exponential backoff with jitter** between optimistic-lock retries instead of immediate retry — prevents thundering-herd on contended accounts.
- Surface metrics: transfers/sec, optimistic conflict rate, idempotency-hit rate, debit-then-credit failure rate, FX rate freshness.
- Add **structured logging** with correlation ids, and emit a domain event on every state change for downstream consumers.
- Implement **request limits**: per-account daily caps, max single-transfer amount, velocity checks — protect against compromised accounts.
- Validate against **frozen accounts** and **AML/sanctions** (OFAC, etc.) before the debit.

---

### Exceptions

#### `AccountNotFoundException`

Thrown by repositories when a lookup by id fails. Maps to `HTTP 404`. Stable error code in production: `ACCOUNT_NOT_FOUND`.

#### `DuplicateTransferException`

Thrown by `TransferService.transfer` when an idempotency key has been seen before. **Carries the original `Transaction`** so the caller can return its details to the client. Maps to `HTTP 200/200` with the existing transaction body (idempotent semantics) — *not* an error.

---

## Cross-cutting requirements

| Requirement | Implemented by | Production-grade form |
|---|---|---|
| Exact-decimal money | `Money` (BigDecimal, HALF_EVEN, scale=2) | Currency-aware scale (JPY/BHD) |
| Immutability | `Money`, `Transaction`, `TransferRequest` | Extend to `Account` |
| Idempotency | `TransferRequest.idempotencyKey` + `TransactionRepository.findByIdempotencyKey` + pre-check in `TransferService` | DB `UNIQUE` constraint on idempotency_key |
| Optimistic concurrency | `Account.version` + `AccountRepository.saveWithOptimisticLock` | SQL `UPDATE ... WHERE version=?` |
| Deadlock prevention | Lock by sorted account id in `TransferService` | DB row-level locks (`SELECT ... FOR UPDATE`) |
| Atomicity | "Debit, then credit; FAILED record on partial" | DB transaction or saga + outbox |
| External-service resilience | `FxService` cache + breaker + stale fallback | Resilience4j + Redis shared cache + rate quoting |
| Audit trail | Append-only `TransactionRepository` | Immutable event log + outbox → Kafka |
| Domain validation | Exceptions in `Money`, `Account`, `TransferRequest` | Same + AML/sanctions/limits checks |

---

## End-to-end flow

A successful `POST /transfers` request flows like this:

```
HTTP layer
    │ build TransferRequest
    ▼
TransferService.transfer
    │
    ├─ 1. TransactionRepository.findByIdempotencyKey  → if present, throw DuplicateTransferException
    │
    ├─ 2. retry loop (up to MAX_RETRIES on OptimisticLockException)
    │      └─ executeTransfer:
    │            ├─ AccountRepository.findById (from, to)
    │            ├─ FxService.convert  → creditAmount + fxRate
    │            ├─ lock by sorted id (deadlock-free)
    │            ├─ re-read accounts inside lock (fresh versions)
    │            ├─ Account.debit  → AccountRepository.saveWithOptimisticLock
    │            ├─ Account.credit → AccountRepository.saveWithOptimisticLock
    │            │     └─ on failure: save FAILED Transaction, log severe, throw
    │            └─ TransactionRepository.save (COMPLETED)
    ▼
return Transaction
```

A retried request with the same idempotency key short-circuits at step 1 — no money moves, the original transaction is returned.

---

## Production hardening checklist

The current code is a faithful study model. To take it to production, the changes that matter most are:

- [ ] Replace in-memory repositories with a relational DB; wrap debit + credit + transaction-save in a single `BEGIN/COMMIT`.
- [ ] Add an **outbox** table + Kafka publisher; downstream services subscribe instead of polling.
- [ ] Make `Account` immutable; mutation returns a new instance.
- [ ] Replace `String currency` with a `Currency` type that carries its own minor-unit precision.
- [ ] Switch FX rate from `double` to `BigDecimal` everywhere.
- [ ] Move `FxService` cache to **Redis**; replace the homegrown breaker with **Resilience4j**.
- [ ] Add **rate quoting** — lock a quoted FX rate for N seconds and reference it from `TransferRequest`.
- [ ] Add **exponential backoff with jitter** between optimistic-lock retries.
- [ ] Add **structured logging + correlation ids** and emit domain events on every state change.
- [ ] Add metrics: transfer rate, optimistic-conflict rate, idempotency-hit rate, FX freshness, breaker state.
- [ ] Add **AML / sanctions / velocity / per-account limits** checks before debit.
- [ ] Add account **status** (ACTIVE/FROZEN/CLOSED) and refuse transfers on non-active accounts.
- [ ] Add **expiry** on `idempotencyKey` (bound storage retention).
- [ ] Add **distributed tracing** (OpenTelemetry) across the HTTP boundary, the DB, and the FX provider.
- [ ] Run **chaos tests**: kill the FX provider mid-burst, partition the DB, slam concurrent transfers between the same pair of accounts.
