# KronoLedger

**Production-Grade Idempotent Double-Entry Payment Ledger & Transactional Webhook Delivery Engine**

Built with **Java 25 LTS (Virtual Threads) · Spring Boot 4.2.0 · PostgreSQL 17 · Flyway · Redis (Lua) · RabbitMQ 4 · Docker · Testcontainers 2 · Prometheus & Grafana · k6**.

## System Architecture

```mermaid
flowchart LR
    Client["Client / Ops Console / k6"] -->|"X-Api-Key + Idempotency-Key"| Auth["Security & Correlation Filter"]
    Auth --> RL["Redis Lua Sliding-Window Limiter"]
    RL --> API["KronoLedger API (Java 25 · Spring Boot 4.2)"]

    subgraph PG["PostgreSQL 17 (Single ACID Transaction)"]
        Idem["idempotency_keys"]
        Acc["accounts (ORDER BY id ASC FOR UPDATE)"]
        Ledger["journal_entries + ledger_lines (Immutable)"]
        Outbox["outbox_events (PENDING)"]
    end

    API -->|"Atomic Tx"| PG
    Outbox -->|"FOR UPDATE SKIP LOCKED"| Relay["Outbox Relay Worker"]
    Relay -->|"Publisher Confirms"| RMQ["RabbitMQ 4"]
    RMQ --> MainQ["krono.webhooks.deliver"]
    MainQ --> Worker["Webhook Consumer (HMAC-SHA256 + SSRF Guard)"]
    Worker -->|"2xx"| Merchant["Merchant Webhook"]
    Worker -->|"5xx / Timeout"| RetryQ["TTL Retry Queues (5s -> 30s -> 2m -> 10m)"]
    RetryQ -->|"TTL Expired"| MainQ
    RetryQ -->|"Max Attempts"| DLQ["krono.webhooks.dlq"]
```

## Atomic Transfer Sequence

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant S as TransferService
    participant DB as PostgreSQL 17
    participant O as OutboxRelayWorker
    participant Q as RabbitMQ 4
    participant W as WebhookConsumer

    C->>S: POST /api/v1/transfers (Idempotency-Key)
    S->>DB: BEGIN + INSERT idempotency_keys ON CONFLICT DO NOTHING
    S->>DB: SELECT accounts WHERE id IN (min, max) ORDER BY id ASC FOR UPDATE
    S->>DB: INSERT journal_entries + DEBIT/CREDIT ledger_lines + outbox_events
    S->>DB: COMMIT
    S-->>C: 201 Created
    O->>DB: SELECT PENDING outbox_events FOR UPDATE SKIP LOCKED
    O->>Q: Publish transfer.completed
    Q->>W: Deliver signed HMAC-SHA256 webhook (retry -> DLQ on 5xx)
```

## Quick Start

```bash
docker compose up -d
./backend/mvnw -f backend/pom.xml verify
./backend/mvnw -f backend/pom.xml spring-boot:run -Dspring-boot.run.profiles=local
```
