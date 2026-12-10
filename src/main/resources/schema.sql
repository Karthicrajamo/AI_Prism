CREATE TABLE IF NOT EXISTS virtual_keys (
    virtual_key        VARCHAR(128) PRIMARY KEY,
    team               VARCHAR(128) NOT NULL,
    monthly_budget_usd DECIMAL(24, 10) NOT NULL,
    rpm                INT NOT NULL,
    tpm                INT,
    model_allowlist    VARCHAR(1024) NOT NULL,
    cache_enabled      BOOLEAN NOT NULL,
    cache_threshold    DOUBLE PRECISION,
    status             VARCHAR(16) NOT NULL,
    created_at         VARCHAR(32) NOT NULL
);

CREATE TABLE IF NOT EXISTS request_logs (
    request_id         VARCHAR(64) PRIMARY KEY,
    virtual_key        VARCHAR(128),
    requested_model    VARCHAR(128),
    resolved_provider  VARCHAR(64),
    resolved_model     VARCHAR(128),
    status             VARCHAR(48) NOT NULL,
    stream             BOOLEAN NOT NULL,
    prompt_tokens      INT NOT NULL,
    completion_tokens  INT NOT NULL,
    cost_usd           DECIMAL(24, 10) NOT NULL,
    cache_status       VARCHAR(8),
    fallback           BOOLEAN NOT NULL,
    route_reason       VARCHAR(2000),
    retries            INT NOT NULL,
    latency_ms         INT,
    upstream_ms        INT,
    error              VARCHAR(1000),
    created_at         VARCHAR(32) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_logs_key_time ON request_logs (virtual_key, created_at);

CREATE TABLE IF NOT EXISTS usage_monthly (
    virtual_key        VARCHAR(128) NOT NULL,
    billing_month      VARCHAR(7) NOT NULL,
    requests           BIGINT NOT NULL,
    prompt_tokens      BIGINT NOT NULL,
    completion_tokens  BIGINT NOT NULL,
    cost_usd           DECIMAL(24, 10) NOT NULL,
    cache_hits         BIGINT NOT NULL,
    PRIMARY KEY (virtual_key, billing_month)
);

CREATE TABLE IF NOT EXISTS cache_entries (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    virtual_key        VARCHAR(128) NOT NULL,
    scope              VARCHAR(256) NOT NULL,
    prompt_text        VARCHAR(10000) NOT NULL,
    embedding          BLOB NOT NULL,
    response_json      VARCHAR(100000) NOT NULL,
    created_at         BIGINT NOT NULL,
    expires_at         BIGINT NOT NULL,
    hit_count          INT NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_cache_scope ON cache_entries (virtual_key, scope);
