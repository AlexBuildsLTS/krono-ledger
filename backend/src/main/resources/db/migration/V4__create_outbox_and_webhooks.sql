CREATE TABLE outbox_events (
    id                  UUID PRIMARY KEY,
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    aggregate_type      VARCHAR(64) NOT NULL,
    aggregate_id        UUID NOT NULL,
    event_type          VARCHAR(64) NOT NULL,
    payload             JSONB NOT NULL,
    status              VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    retry_count         INT NOT NULL DEFAULT 0,
    available_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_pending ON outbox_events(available_at, created_at) WHERE status = 'PENDING';

CREATE TABLE webhook_endpoints (
    id                  UUID PRIMARY KEY,
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    target_url          VARCHAR(512) NOT NULL,
    signing_secret      VARCHAR(128) NOT NULL,
    subscribed_events   TEXT[] NOT NULL DEFAULT ARRAY['transfer.completed', 'transfer.reversed'],
    is_active           BOOLEAN NOT NULL DEFAULT TRUE,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_webhook_endpoints_tenant ON webhook_endpoints(tenant_id) WHERE is_active = TRUE;

CREATE TABLE webhook_deliveries (
    id                  UUID PRIMARY KEY,
    outbox_event_id     UUID NOT NULL REFERENCES outbox_events(id),
    endpoint_id         UUID NOT NULL REFERENCES webhook_endpoints(id),
    attempt_number      INT NOT NULL DEFAULT 1,
    status              VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'DELIVERED', 'RETRYING', 'DEAD_LETTERED')),
    http_status         INT,
    latency_ms          INT,
    error_message       TEXT,
    next_retry_at       TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_webhook_deliveries_status ON webhook_deliveries(status, created_at DESC);
CREATE INDEX idx_webhook_deliveries_endpoint ON webhook_deliveries(endpoint_id, created_at DESC);
