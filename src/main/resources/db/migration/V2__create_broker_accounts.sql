CREATE TABLE broker_accounts (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id),
    broker VARCHAR(16) NOT NULL CHECK (broker = 'KIS'),
    is_mock BOOLEAN NOT NULL,
    account_ref UUID NOT NULL,
    disconnected_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, broker, is_mock, account_ref)
);

CREATE TABLE broker_account_credentials (
    broker_account_id BIGINT PRIMARY KEY REFERENCES broker_accounts(id),
    account_fingerprint BYTEA NOT NULL UNIQUE CHECK (octet_length(account_fingerprint) = 32),
    key_version INTEGER NOT NULL CHECK (key_version > 0),
    nonce BYTEA NOT NULL CHECK (octet_length(nonce) = 12),
    ciphertext BYTEA NOT NULL CHECK (octet_length(ciphertext) > 16),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (key_version, nonce)
);
