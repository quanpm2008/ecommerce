CREATE TABLE chat_sessions (
    session_id UUID PRIMARY KEY,
    owner_user_id UUID NOT NULL,
    account_type VARCHAR(16) NOT NULL CHECK (account_type IN ('CUSTOMER', 'SELLER')),
    shown_product_ids TEXT NOT NULL DEFAULT '[]',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX chat_sessions_owner_idx
    ON chat_sessions (owner_user_id, updated_at DESC);

CREATE INDEX chat_sessions_expires_idx
    ON chat_sessions (expires_at);

CREATE TABLE chat_turns (
    turn_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES chat_sessions(session_id) ON DELETE CASCADE,
    turn_index INT NOT NULL,
    role VARCHAR(16) NOT NULL CHECK (role IN ('USER', 'ASSISTANT')),
    content TEXT NOT NULL,
    tier VARCHAR(32),
    fallback BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (session_id, turn_index)
);

CREATE INDEX chat_turns_session_idx
    ON chat_turns (session_id, turn_index DESC);

CREATE TABLE user_rate_limit_buckets (
    user_id UUID NOT NULL,
    window_minute BIGINT NOT NULL,
    request_count INT NOT NULL,
    PRIMARY KEY (user_id, window_minute)
);

CREATE TABLE assistant_daily_quota (
    user_id UUID NOT NULL,
    usage_date DATE NOT NULL,
    llm_calls INT NOT NULL,
    PRIMARY KEY (user_id, usage_date)
);

CREATE TABLE assistant_runtime_config (
    config_key VARCHAR(64) PRIMARY KEY,
    config_value VARCHAR(255) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

INSERT INTO assistant_runtime_config (config_key, config_value, updated_at)
VALUES ('llm_enabled', 'true', NOW())
ON CONFLICT (config_key) DO NOTHING;
