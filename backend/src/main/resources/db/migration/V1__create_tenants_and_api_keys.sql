CREATE TABLE tenants (
    id          UUID PRIMARY KEY,
    name        VARCHAR(120) NOT NULL,
    status      VARCHAR(20) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE api_keys (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    key_prefix      VARCHAR(32) NOT NULL UNIQUE,
    secret_hash     CHAR(64) NOT NULL,
    label           VARCHAR(80) NOT NULL,
    scopes          TEXT[] NOT NULL DEFAULT ARRAY['ledger:read', 'ledger:write', 'webhooks:manage'],
    is_active       BOOLEAN NOT NULL DEFAULT TRUE,
    last_used_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_api_keys_tenant ON api_keys(tenant_id);
