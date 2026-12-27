-- Existing rows remain limit orders. A market risk ceiling is never a submitted price.
ALTER TABLE live_orders
    ALTER COLUMN limit_price DROP NOT NULL,
    ADD COLUMN action_kind varchar(8) NOT NULL DEFAULT 'LIMIT',
    ADD COLUMN original_id uuid,
    ADD COLUMN market_risk_price bigint CHECK (market_risk_price > 0),
    ADD CONSTRAINT live_action_shape CHECK (
        (action_kind='LIMIT' AND original_id IS NULL AND limit_price IS NOT NULL AND market_risk_price IS NULL)
        OR (action_kind='MARKET' AND original_id IS NULL AND limit_price IS NULL AND market_risk_price IS NOT NULL)
        OR (action_kind='REVISE' AND original_id IS NOT NULL AND num_nonnulls(limit_price, market_risk_price)=1)
        OR (action_kind='CANCEL' AND original_id IS NOT NULL AND limit_price IS NULL AND market_risk_price IS NULL)
    ),
    ADD CONSTRAINT live_distinct_parent CHECK (original_id IS DISTINCT FROM id),
    ADD CONSTRAINT live_parent_scope UNIQUE (id, user_id, account_id, trading_day, symbol, side);

ALTER TABLE live_orders ADD CONSTRAINT live_action_parent
    FOREIGN KEY (original_id, user_id, account_id, trading_day, symbol, side)
    REFERENCES live_orders (id, user_id, account_id, trading_day, symbol, side);

CREATE INDEX live_actions_by_parent ON live_orders(original_id) WHERE original_id IS NOT NULL;
-- At most one in-flight change per original. Unknown receipts cannot be resubmitted.
CREATE UNIQUE INDEX live_change_in_flight ON live_orders(original_id)
    WHERE original_id IS NOT NULL AND state IN ('SUBMITTING', 'UNKNOWN');
