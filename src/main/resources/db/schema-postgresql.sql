-- Engine gateway schema (PostgreSQL). Idempotent: safe to run on every start and
-- upgrades databases created by earlier versions in place.

CREATE TABLE IF NOT EXISTS gateway_routes (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    route_id            VARCHAR(255) NOT NULL,
    uri                 VARCHAR(512) NOT NULL,
    predicates_json     TEXT,
    filters_json        TEXT,
    route_order         INTEGER NOT NULL DEFAULT 0,
    is_active           BOOLEAN NOT NULL DEFAULT TRUE,
    owner_id            VARCHAR(255)
);
ALTER TABLE gateway_routes ADD COLUMN IF NOT EXISTS lb_strategy VARCHAR(32) NOT NULL DEFAULT 'ROUND_ROBIN';
ALTER TABLE gateway_routes ADD COLUMN IF NOT EXISTS admission_mode VARCHAR(32) NOT NULL DEFAULT 'ADAPTIVE_FAIR';
ALTER TABLE gateway_routes ADD COLUMN IF NOT EXISTS max_rps DOUBLE PRECISION;
CREATE UNIQUE INDEX IF NOT EXISTS uq_gateway_routes_route_id ON gateway_routes (route_id);

CREATE TABLE IF NOT EXISTS backend_instances (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    route_id        VARCHAR(255) NOT NULL,
    url             VARCHAR(512) NOT NULL,
    weight          INTEGER NOT NULL DEFAULT 1,
    is_active       BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (route_id, url)
);
CREATE INDEX IF NOT EXISTS idx_backend_instances_route_id ON backend_instances (route_id);

CREATE TABLE IF NOT EXISTS api_clients (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    client_name         VARCHAR(255) NOT NULL,
    client_id           VARCHAR(255) NOT NULL UNIQUE,
    is_suspended        BOOLEAN NOT NULL DEFAULT FALSE
);
ALTER TABLE api_clients ADD COLUMN IF NOT EXISTS key_hash VARCHAR(64);
ALTER TABLE api_clients ADD COLUMN IF NOT EXISTS key_prefix VARCHAR(16);
ALTER TABLE api_clients ADD COLUMN IF NOT EXISTS weight DOUBLE PRECISION NOT NULL DEFAULT 1.0;
ALTER TABLE api_clients ADD COLUMN IF NOT EXISTS quota_rps DOUBLE PRECISION;
ALTER TABLE api_clients ADD COLUMN IF NOT EXISTS quota_burst DOUBLE PRECISION;
ALTER TABLE api_clients ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT NOW();
CREATE UNIQUE INDEX IF NOT EXISTS uq_api_clients_key_hash ON api_clients (key_hash);
