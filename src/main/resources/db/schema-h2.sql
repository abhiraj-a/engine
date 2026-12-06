-- Engine gateway schema (H2, used by the local profile and tests).

CREATE TABLE IF NOT EXISTS gateway_routes (
    id                  UUID DEFAULT RANDOM_UUID() PRIMARY KEY,
    route_id            VARCHAR(255) NOT NULL UNIQUE,
    uri                 VARCHAR(512) NOT NULL,
    predicates_json     CLOB,
    filters_json        CLOB,
    route_order         INTEGER DEFAULT 0 NOT NULL,
    is_active           BOOLEAN DEFAULT TRUE NOT NULL,
    owner_id            VARCHAR(255),
    lb_strategy         VARCHAR(32) DEFAULT 'ROUND_ROBIN' NOT NULL,
    admission_mode      VARCHAR(32) DEFAULT 'ADAPTIVE_FAIR' NOT NULL,
    max_rps             DOUBLE PRECISION
);

CREATE TABLE IF NOT EXISTS backend_instances (
    id              UUID DEFAULT RANDOM_UUID() PRIMARY KEY,
    route_id        VARCHAR(255) NOT NULL,
    url             VARCHAR(512) NOT NULL,
    weight          INTEGER DEFAULT 1 NOT NULL,
    is_active       BOOLEAN DEFAULT TRUE NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
    CONSTRAINT uq_backend_route_url UNIQUE (route_id, url)
);

CREATE TABLE IF NOT EXISTS api_clients (
    id                  UUID DEFAULT RANDOM_UUID() PRIMARY KEY,
    client_name         VARCHAR(255) NOT NULL,
    client_id           VARCHAR(255) NOT NULL UNIQUE,
    key_hash            VARCHAR(64) UNIQUE,
    key_prefix          VARCHAR(16),
    weight              DOUBLE PRECISION DEFAULT 1.0 NOT NULL,
    quota_rps           DOUBLE PRECISION,
    quota_burst         DOUBLE PRECISION,
    is_suspended        BOOLEAN DEFAULT FALSE NOT NULL,
    created_at          TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL
);
