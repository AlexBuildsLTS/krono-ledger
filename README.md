# KronoLedger

Idempotent double-entry payment ledger and transactional webhook delivery engine built with **Java 25 LTS** and **Spring Boot 4.2.0**.

KronoLedger implements the core reliability and correctness primitives required in real financial backends: immutable double-entry bookkeeping in integer minor units, deadlock-free concurrent transfers, PostgreSQL-backed idempotency, atomic Redis Lua rate limiting, a transactional outbox with RabbitMQ publisher confirms, and HMAC-signed webhook delivery with TTL backoff queues, SSRF defense, and dead-letter replay.

---

## Tech Stack

| Layer            | Technology                        | Version              | Role                                                                |
| ---------------- | --------------------------------- | -------------------- | ------------------------------------------------------------------- |
| Runtime          | Java LTS (Virtual Threads)        | 25                   | Application runtime (`spring.threads.virtual.enabled=true`)         |
| Framework        | Spring Boot                       | 4.2.0                | Web MVC, JDBC Client, Data JPA, Security, AMQP, Redis, Actuator     |
| Primary Database | PostgreSQL                        | 17                   | ACID ledger store, row-level locks, immutability triggers, outbox   |
| Migrations       | Flyway                            | 12.11                | Versioned schema migrations (`V1`–`V5`)                             |
| Rate Limiting    | Redis + Lua                       | 7                    | Atomic per-API-key sliding-window rate limiter                      |
| Message Broker   | RabbitMQ                          | 4.0                  | Event fanout, publisher confirms, TTL retry queues, DLQ             |
| API Docs         | springdoc-openapi                 | 3.2.1                | OpenAPI 3 / Swagger UI (`/swagger-ui.html`)                         |
| Observability    | Micrometer + Prometheus + Grafana | Micrometer 1.18      | Custom domain counters, `/actuator/prometheus`, structured logs     |
| Testing          | JUnit 5 + Testcontainers          | Testcontainers 2.0.5 | Unit tests + live PostgreSQL, RabbitMQ, and Redis integration tests |

---

## System Architecture

```mermaid
flowchart LR
    Client["API Client"] -->|"X-Api-Key + Idempotency-Key"| Corr["CorrelationIdFilter"]
    Corr --> Auth["ApiKeyAuthFilter (SHA-256)"]
    Auth --> RL["RateLimitFilter (Redis Lua)"]
    RL --> API["KronoLedger API (Java 25 · Spring Boot 4.2)"]

    subgraph PG["PostgreSQL 17 (Single ACID Transaction)"]
        Idem["idempotency_keys"]
        Acc["accounts (ORDER BY id ASC FOR UPDATE)"]
        Ledger["journal_entries + ledger_lines (Immutable)"]
        Outbox["outbox_events (PENDING)"]
    end

    API -->|"Atomic Tx"| PG
    Outbox -->|"FOR NO KEY UPDATE SKIP LOCKED"| Relay["OutboxRelayWorker"]
    Relay -->|"Publisher Confirms + Mandatory"| RMQ["RabbitMQ 4 (krono.events.exchange)"]
    RMQ --> MainQ["krono.webhooks.deliver"]
    MainQ --> Worker["WebhookConsumer (HMAC-SHA256 + SSRF Guard)"]
    Worker -->|"2xx"| Merchant["Merchant Endpoint"]
    Worker -->|"Non-2xx / Timeout"| RetryQ["TTL Retry Queues (5s -> 30s -> 2m -> 10m)"]
    RetryQ -->|"TTL Expired"| MainQ
    RetryQ -->|"Attempt 5 Failed"| DLQ["krono.webhooks.dlq"]
```

### Atomic Transfer & Outbox Flow

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant T as TransferService
    participant DB as PostgreSQL 17
    participant O as OutboxRelayWorker
    participant Q as RabbitMQ 4
    participant W as WebhookConsumer

    C->>T: POST /api/v1/transfers (Idempotency-Key)
    T->>DB: INSERT idempotency_keys ON CONFLICT DO NOTHING
    T->>DB: SELECT accounts WHERE id IN (?, ?) ORDER BY id ASC FOR UPDATE
    T->>DB: INSERT journal_entries + DEBIT/CREDIT ledger_lines + outbox_events
    T->>DB: UPDATE accounts SET balance_minor, version = version + 1
    T->>DB: UPDATE idempotency_keys SET status = 'COMPLETED' & COMMIT
    T-->>C: 201 Created (X-Idempotency-Replayed: false)
    O->>DB: SELECT PENDING outbox_events FOR NO KEY UPDATE SKIP LOCKED
    O->>Q: Publish fanout envelope (persistent, correlated confirm)
    Q-->>O: Broker ACK
    O->>DB: UPDATE outbox_events SET status = 'PUBLISHED'
    Q->>W: Consume transfer.completed -> fanout -> HTTP POST (HMAC-SHA256)
```

---

## Core Engineering Decisions

### 1. Immutable Double-Entry Ledger

- **Exact integer money:** All monetary values use minor units (`BIGINT`, e.g., öre/cents) validated by the `Money` value object (`amountMinor > 0`, 3-letter ISO-4217 uppercase currency). Floating-point types are never used.
- **Database-enforced immutability:** `V2__create_accounts_and_ledger_tables.sql` attaches `BEFORE UPDATE OR DELETE` triggers (`prevent_ledger_mutation()`) to both `journal_entries` and `ledger_lines`. Corrections are only possible via compensating `REVERSAL` entries (`POST /api/v1/transfers/{entryId}/reverse`), backed by `UNIQUE (reverses_entry_id)` to block double reversals.
- **Zero-sum reconciliation:** `GET /api/v1/reconciliation/verify` recomputes every account balance directly from `ledger_lines`, compares it against cached `accounts.balance_minor`, and checks global debit/credit equality and net-zero sum.

### 2. Deadlock-Free Concurrency & Overdraft Protection

- **Deterministic lock ordering:** `TransferService` and `ReversalService` lock both participating accounts in a single statement using `WHERE tenant_id = :tenantId AND id IN (:firstId, :secondId) ORDER BY id ASC FOR UPDATE`. Bidirectional transfers (`A -> B` and `B -> A` at the same instant) always acquire locks in identical UUID order, preventing circular wait deadlocks.
- **Defense in depth:** Application balance validation, `Math.addExact` / `Math.subtractExact` overflow guards, and PostgreSQL's `CHECK (allow_negative = TRUE OR balance_minor >= 0)` constraint prevent overdrafts even under heavy contention.
- **Account lifecycle invariants:** Closing an account requires a zero balance, and `CLOSED` is a terminal state (`409 Conflict`). Concurrent duplicate account creations translate unique constraint violations cleanly into `409 Conflict`.

### 3. Concurrent Idempotency

- Every mutating transfer or reversal requires an `Idempotency-Key` header.
- `IdempotencyService` inserts a row into `idempotency_keys` using `ON CONFLICT (tenant_id, idempotency_key) DO NOTHING` inside the main database transaction. Concurrent retries block on the unique index until the first transaction commits, then read and replay the exact saved `JournalEntryResponse` with `X-Idempotency-Replayed: true`.
- `RequestHasher` computes a canonical SHA-256 fingerprint over the payload and key-sorted metadata map. Reusing an `Idempotency-Key` with a different payload or endpoint path returns `422 Unprocessable Content`.

### 4. Transactional Outbox & Reliable Webhook Delivery

- **No dual-write drift:** `outbox_events` rows are written in the same PostgreSQL transaction as the ledger lines. If the transaction rolls back, no event is emitted; if it commits, the event is guaranteed to be published.
- **Low-contention relay:** `OutboxRelayWorker` polls pending events using the partial index `idx_outbox_pending` (`status = 'PENDING'`) and `FOR NO KEY UPDATE SKIP LOCKED`, allowing multiple relay workers to scale horizontally without blocking foreign-key `FOR KEY SHARE` locks taken when inserting `webhook_deliveries`.
- **Publisher confirms & mandatory routing:** Each message is sent as persistent with a correlated `CorrelationData` handle (`spring.rabbitmq.publisher-confirm-type=correlated`, `mandatory=true`). An event is marked `PUBLISHED` only after receiving a broker `ACK` with no `basic.return`; otherwise it backs off exponentially up to 10 retries before moving to `FAILED`.
- **TTL retry queues & DLQ replay:** `WebhookConsumer` handles fanout and targeted deliveries idempotently. Failed deliveries (non-2xx, connection error, timeout) are routed through four durable RabbitMQ TTL queues (`retry.1`..`retry.4`: `5s`, `30s`, `2m`, `10m`) dead-lettering back to `krono.webhooks.deliver`. After 5 failed attempts the delivery moves to `DEAD_LETTERED` and `krono.webhooks.dlq`, where operators can re-enqueue it via `POST /api/v1/webhooks/dlq/{deliveryId}/replay` (protected by `FOR UPDATE OF wd`).

### 5. Security & Operational Hardening

- **API key auth:** Keys use `<prefix>.<secret>` format. `ApiKeyAuthFilter` looks up active keys by indexed prefix and compares SHA-256 hashes in constant time (`MessageDigest.isEqual`).
- **Redis Lua sliding-window rate limiter:** `RateLimitService` executes `scripts/sliding_window_rate_limit.lua` atomically per API key using a Redis sorted set (`ZREMRANGEBYSCORE` + `ZCARD` + `ZADD` + `PEXPIRE`). Emits `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `429 Too Many Requests` (`Retry-After` + RFC 9457 body) on exhaustion, failing open with a Micrometer error counter if Redis is unavailable.
- **Webhook signing & SSRF defense:** Payloads are signed with `X-Krono-Signature: t=<epoch>,v1=<hmac_sha256_hex>` and verified in constant time with replay-window checks. `SsrfGuard` requires HTTPS, rejects embedded URL credentials, blocks loopback, RFC 1918 private networks, link-local / cloud metadata (`169.254.0.0/16`), CGNAT (`100.64.0.0/10`), `0.0.0.0/8`, and IPv6 ULA (`fc00::/7`), and re-validates resolved IPs on every delivery attempt with redirects disabled (`HttpClient.Redirect.NEVER`).
- **Correlation ID & RFC 9457 errors:** `CorrelationIdFilter` restricts incoming `X-Correlation-Id` values to `[A-Za-z0-9._-]{1,64}` to prevent log forging and JSON injection. `GlobalExceptionHandler` maps domain, validation, parameter-type, and transport errors into consistent `application/problem+json` payloads containing `errorCode` and `correlationId`.

---

## Database Schema (Flyway Migrations)

| Migration                                   | Tables / Objects                                                     | Key Constraints & Indexes                                                                                              |
| ------------------------------------------- | -------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `V1__create_tenants_and_api_keys.sql`       | `tenants`, `api_keys`                                                | Unique `key_prefix`, SHA-256 `CHAR(64)` `secret_hash`, `idx_api_keys_tenant`                                           |
| `V2__create_accounts_and_ledger_tables.sql` | `accounts`, `journal_entries`, `ledger_lines`, immutability triggers | `uq_accounts_tenant_ref`, `chk_balance_non_negative`, `UNIQUE (reverses_entry_id)`, `BEFORE UPDATE OR DELETE` triggers |
| `V3__create_idempotency_keys.sql`           | `idempotency_keys`                                                   | `uq_tenant_idempotency_key`, JSONB response cache, `idx_idempotency_expires`                                           |
| `V4__create_outbox_and_webhooks.sql`        | `outbox_events`, `webhook_endpoints`, `webhook_deliveries`           | Partial index `idx_outbox_pending (available_at, created_at) WHERE status = 'PENDING'`, active endpoint index          |
| `V5__seed_demo_sandbox_tenant.sql`          | Sandbox tenant, demo API key, 4 balanced genesis accounts            | Balanced genesis entries totaling 250,000.00 SEK (`totalDebits == totalCredits`, net balance `0`)                      |

---

## API Reference

All `/api/v1/**` endpoints (except `POST /api/v1/sandbox/webhook-sink`) require `X-Api-Key`. Interactive OpenAPI docs are available at `/swagger-ui.html` in local/dev profiles.

| Group                  | Method & Path                                    | Description                                                                                     |
| ---------------------- | ------------------------------------------------ | ----------------------------------------------------------------------------------------------- |
| **Accounts**           | `POST /api/v1/accounts`                          | Create a tenant account (`ASSET`, `LIABILITY`, `REVENUE`, `ESCROW`, `EXTERNAL_CLEARING`)        |
|                        | `GET /api/v1/accounts`                           | List all accounts for the authenticated tenant                                                  |
|                        | `GET /api/v1/accounts/{id}`                      | Fetch account details and current minor-unit balance                                            |
|                        | `PATCH /api/v1/accounts/{id}/status`             | Transition status (`ACTIVE`, `FROZEN`, `CLOSED`)                                                |
| **Ledger & Transfers** | `POST /api/v1/transfers`                         | Execute an atomic double-entry transfer (requires `Idempotency-Key`)                            |
|                        | `GET /api/v1/transfers/{entryId}`                | Retrieve a posted journal entry and its DEBIT/CREDIT lines                                      |
|                        | `POST /api/v1/transfers/{entryId}/reverse`       | Post an immutable compensating reversal (requires `Idempotency-Key`)                            |
|                        | `GET /api/v1/accounts/{accountId}/ledger`        | List immutable ledger lines for an account (`?limit=50`)                                        |
| **Reconciliation**     | `GET /api/v1/reconciliation/verify`              | Verify global zero-sum accounting and cached-vs-computed balances                               |
| **Webhooks & DLQ**     | `POST /api/v1/webhooks/endpoints`                | Register a webhook endpoint (returns `whsec_...` signing secret once)                           |
|                        | `GET /api/v1/webhooks/endpoints`                 | List tenant webhook endpoints                                                                   |
|                        | `DELETE /api/v1/webhooks/endpoints/{endpointId}` | Deactivate a webhook endpoint                                                                   |
|                        | `GET /api/v1/webhooks/deliveries`                | List delivery attempts (`?status=PENDING\|DELIVERED\|RETRYING\|DEAD_LETTERED&limit=50`)         |
|                        | `POST /api/v1/webhooks/dlq/{deliveryId}/replay`  | Re-enqueue a `DEAD_LETTERED` delivery back into RabbitMQ (`202 Accepted`)                       |
| **Webhook Sandbox**    | `POST /api/v1/sandbox/webhook-sink`              | Built-in receiver that verifies HMAC-SHA256 signatures and simulates `HEALTHY`/`FAILING`/`SLOW` |
|                        | `POST /api/v1/sandbox/webhook-sink/mode`         | Switch sandbox mode (`HEALTHY`, `FAILING`, `SLOW` with optional `delayMs`)                      |
|                        | `GET /api/v1/sandbox/webhook-sink/events`        | Inspect recent received webhook deliveries and signature verification results                   |
|                        | `DELETE /api/v1/sandbox/webhook-sink/events`     | Clear recorded sandbox events                                                                   |
| **Observability**      | `GET /actuator/health`                           | Spring Boot liveness/readiness probes (PostgreSQL, Redis, RabbitMQ)                             |
|                        | `GET /actuator/prometheus`                       | Prometheus metrics scrape endpoint                                                              |

### Custom Prometheus Metrics

- `krono_transfers_completed_total{currency}` — completed transfers by ISO currency
- `krono_transfers_reversed_total{currency}` — posted reversals by ISO currency
- `krono_idempotency_hits_total` — replayed idempotent requests
- `krono_outbox_published_total{eventType}` / `krono_outbox_publish_errors_total` — outbox relay throughput and broker errors
- `krono_webhooks_delivered_total` / `krono_webhooks_retried_total{tier}` / `krono_webhooks_dead_lettered_total` — webhook delivery funnel
- `krono_rate_limit_rejected_total` / `krono_rate_limit_redis_errors_total` — rate limiter rejections and fail-open events

---

## Quick Start

### Prerequisites

- **Java 25** (or Docker for containerized builds)
- **Docker** (for local infrastructure and Testcontainers integration tests)

### 1. Start Local Infrastructure

Starts PostgreSQL 17, Redis 7, RabbitMQ 4.0 (with management UI), Prometheus, and Grafana:

```bash
docker compose up -d
```

| Service             | URL / Port                              | Local Credentials                                                              |
| ------------------- | --------------------------------------- | ------------------------------------------------------------------------------ |
| KronoLedger API     | `http://localhost:8080`                 | `X-Api-Key: kl_live_sandbox00000001.demo_secret_for_sandbox_testing_only_32ch` |
| Swagger UI          | `http://localhost:8080/swagger-ui.html` | —                                                                              |
| RabbitMQ Management | `http://localhost:15672`                | `krono` / `krono_dev_pass`                                                     |
| Prometheus          | `http://localhost:9090`                 | —                                                                              |
| Grafana             | `http://localhost:3000`                 | `admin` / `admin`                                                              |

### 2. Run the Full Verification Suite

Runs all unit tests (Surefire) and live Testcontainers integration tests (Failsafe) against real PostgreSQL 17, RabbitMQ 4.0, and Redis 7 containers:

```bash
./backend/mvnw -f backend/pom.xml verify
```

### 3. Run the API Locally

```bash
./backend/mvnw -f backend/pom.xml spring-boot:run -Dspring-boot.run.profiles=local
```

### 4. Sample End-to-End Walkthrough

```bash
export API_KEY="kl_live_sandbox00000001.demo_secret_for_sandbox_testing_only_32ch"

# 1. List seeded sandbox accounts
curl -s http://localhost:8080/api/v1/accounts -H "X-Api-Key: $API_KEY" | jq

# 2. Execute an idempotent transfer of 150.00 SEK (15000 öre) from MERCHANT-ALPHA to MERCHANT-BETA
curl -i -X POST http://localhost:8080/api/v1/transfers \
  -H "X-Api-Key: $API_KEY" \
  -H "Idempotency-Key: demo-tx-001" \
  -H "Content-Type: application/json" \
  -d '{
    "sourceAccountId": "00000000-0000-4000-8000-000000000101",
    "destinationAccountId": "00000000-0000-4000-8000-000000000102",
    "amountMinor": 15000,
    "currency": "SEK",
    "reference": "INV-2026-001",
    "description": "Settlement transfer",
    "metadata": {"channel": "api"}
  }'

# 3. Verify zero-sum ledger reconciliation
curl -s http://localhost:8080/api/v1/reconciliation/verify -H "X-Api-Key: $API_KEY" | jq
```

### 5. Build Production Docker Image

```bash
docker build -t krono-ledger-api:latest ./backend
```

Production profile (`SPRING_PROFILES_ACTIVE=prod`) reads `DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD`, `REDIS_URL`, and `RABBITMQ_URL`, disables local sandbox URLs (`ALLOW_LOCAL_SANDBOX=false`) and Swagger UI (`OPENAPI_ENABLED=false`) by default, and emits single-line JSON logs.

---

## Automated Test Suite

Running `./backend/mvnw -f backend/pom.xml verify` executes **25 automated tests** (7 unit + 18 Testcontainers integration tests):

| Test Suite                 | Type            | Scenarios Verified                                                                                                                                                                      |
| -------------------------- | --------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `MoneyTest`                | Unit (2)        | Positive minor units, ISO-4217 currency validation, zero/negative rejection                                                                                                             |
| `RequestHasherTest`        | Unit (1)        | Deterministic SHA-256 fingerprint independent of metadata key ordering                                                                                                                  |
| `SsrfGuardTest`            | Unit (2)        | Blocks loopback, RFC 1918, `0.0.0.0/8`, `169.254.0.0/16`, IPv6 ULA `fc00::/7`, embedded credentials, non-HTTPS                                                                          |
| `WebhookSignerTest`        | Unit (2)        | Timestamped HMAC-SHA256 signing, tamper detection, replay window expiration                                                                                                             |
| `KronoLedgerApplicationIT` | Integration (2) | Flyway `V1`–`V5` balanced genesis ledger, DB trigger blocking `UPDATE`/`DELETE` on ledger tables                                                                                        |
| `AccountApiIT`             | Integration (5) | API key auth (`401`), account CRUD, freeze/close invariants (`409`), duplicate conflict (`409`), malformed UUID (`400`), correlation ID sanitization, rate-limit headers                |
| `IdempotencyAndReversalIT` | Integration (3) | 10-thread concurrent idempotency storm -> single entry, mutated payload (`422`), immutable reversal + outbox write + duplicate reversal block (`409`), currency & frozen account checks |
| `TransferConcurrencyIT`    | Integration (3) | 50 parallel transfers with zero drift, 50 simultaneous bidirectional transfers with zero deadlocks, 20 parallel overdraft attempts allowing exactly 1 withdrawal                        |
| `OutboxAndWebhookRetryIT`  | Integration (3) | Full Outbox -> RabbitMQ -> 5 failing webhook attempts -> DLQ -> manual replay -> `200 OK` with valid HMAC-SHA256, SSRF `400`, unsupported event type `400`                              |
| `RateLimitIT`              | Integration (2) | Atomic Redis 7 Lua sliding-window quota enforcement and RFC 9457 `429` filter response                                                                                                  |

---

## Project Structure

```text
krono-ledger/
├── docker-compose.yml                  # PostgreSQL 17, Redis 7, RabbitMQ 4, Prometheus, Grafana
├── infra/
│   ├── prometheus/prometheus.yml       # Actuator scrape configuration
│   └── grafana/provisioning/           # Pre-wired Prometheus datasource
└── backend/
    ├── Dockerfile                      # Multi-stage Java 25 Alpine build (non-root runtime user)
    ├── pom.xml                         # Spring Boot 4.2.0, Java 25, Surefire + Failsafe
    └── src/
        ├── main/
        │   ├── java/com/kronoledger/
        │   │   ├── account/            # Account CRUD, status lifecycle, JPA repository
        │   │   ├── common/             # RabbitMQ topology, OpenAPI, RFC 9457 exception handling
        │   │   ├── idempotency/        # PostgreSQL idempotency lock/replay & canonical SHA-256 hasher
        │   │   ├── ledger/             # TransferService, ReversalService, ReconciliationService, Money
        │   │   ├── outbox/             # OutboxRelayWorker (FOR NO KEY UPDATE SKIP LOCKED + confirms)
        │   │   ├── security/           # CorrelationIdFilter, ApiKeyAuthFilter, RateLimitService/Filter
        │   │   └── webhook/            # WebhookConsumer, WebhookService, WebhookSigner, SsrfGuard, Sandbox
        │   └── resources/
        │       ├── application*.yml    # Base, local, and production profiles
        │       ├── logback-spring.xml  # Human-readable dev logs + JSON-escaped prod logs
        │       ├── db/migration/       # Flyway V1–V5 SQL migrations
        │       └── scripts/            # Redis Lua sliding-window rate limiter script
        └── test/
            ├── java/com/kronoledger/
            │   ├── unit/               # Fast deterministic domain & security unit tests
            │   └── integration/        # Testcontainers 2.0.5 PostgreSQL + RabbitMQ + Redis IT suite
            └── resources/application-test.yml
```
