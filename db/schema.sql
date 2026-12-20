-- PostgreSQL 17。仅在新的学习库中执行，本文件不删除现有数据。
CREATE TABLE t_billing_account (
    user_id BIGINT PRIMARY KEY,
    balance NUMERIC(32,12) NOT NULL CHECK (balance >= 0),
    total_spent NUMERIC(32,12) NOT NULL DEFAULT 0 CHECK (total_spent >= 0),
    billing_rate NUMERIC(32,12) NOT NULL DEFAULT 1 CHECK (billing_rate > 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE t_pool_account (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    consumed NUMERIC(32,12) NOT NULL DEFAULT 0 CHECK (consumed >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
INSERT INTO t_pool_account(id) VALUES (1);

CREATE TABLE t_balance_hold (
    request_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES t_billing_account(user_id),
    api_key_id VARCHAR(128) NOT NULL,
    call_id VARCHAR(128) NOT NULL,
    model_id VARCHAR(128) NOT NULL,
    body_hash CHAR(64) NOT NULL,
    body_bytes INTEGER NOT NULL CHECK (body_bytes > 0),
    max_output INTEGER NOT NULL CHECK (max_output > 0),
    amount NUMERIC(32,12) NOT NULL CHECK (amount > 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('open','settled','released','expired')),
    charged NUMERIC(32,12) NOT NULL DEFAULT 0 CHECK (charged >= 0),
    overage NUMERIC(32,12) NOT NULL DEFAULT 0 CHECK (overage >= 0),
    created_at TIMESTAMPTZ NOT NULL,
    settled_at TIMESTAMPTZ,
    input_price NUMERIC(32,12) NOT NULL,
    output_price NUMERIC(32,12) NOT NULL,
    cache_read_price NUMERIC(32,12) NOT NULL,
    cache_write_price NUMERIC(32,12) NOT NULL,
    peak_enabled BOOLEAN NOT NULL,
    off_peak_input_price NUMERIC(32,12) NOT NULL,
    off_peak_output_price NUMERIC(32,12) NOT NULL,
    group_rate NUMERIC(32,12) NOT NULL,
    billing_rate NUMERIC(32,12) NOT NULL,
    UNIQUE (user_id, call_id),
    UNIQUE (user_id, request_id)
);
CREATE INDEX idx_hold_user_status ON t_balance_hold(user_id, status);
CREATE INDEX idx_hold_open_time ON t_balance_hold(created_at) WHERE status='open';

CREATE TABLE t_billing_record (
    request_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    api_key_id VARCHAR(128) NOT NULL,
    model_id VARCHAR(128) NOT NULL,
    provider_code VARCHAR(128) NOT NULL,
    input_tokens BIGINT NOT NULL,
    output_tokens BIGINT NOT NULL,
    cache_read_tokens BIGINT NOT NULL,
    cache_write_tokens BIGINT NOT NULL,
    usage_estimated BOOLEAN NOT NULL,
    cost_basis NUMERIC(32,12) NOT NULL CHECK (cost_basis >= 0),
    cost NUMERIC(32,12) NOT NULL CHECK (cost >= 0),
    billing_rate NUMERIC(32,12) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (user_id, request_id) REFERENCES t_balance_hold(user_id, request_id)
);
CREATE INDEX idx_bill_user_time ON t_billing_record(user_id, created_at);

CREATE TABLE t_quota_ledger (
    request_id VARCHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK (kind = 'overage'),
    amount NUMERIC(32,12) NOT NULL CHECK (amount > 0),
    balance_after NUMERIC(32,12) NOT NULL CHECK (balance_after >= 0),
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (user_id, request_id) REFERENCES t_balance_hold(user_id, request_id)
);
