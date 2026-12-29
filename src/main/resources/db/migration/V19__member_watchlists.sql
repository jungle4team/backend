CREATE TABLE watchlists (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    stock_id bigint NOT NULL REFERENCES stocks(id),
    added_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    PRIMARY KEY (user_id, stock_id)
);

CREATE INDEX watchlists_stock_idx ON watchlists (stock_id);
