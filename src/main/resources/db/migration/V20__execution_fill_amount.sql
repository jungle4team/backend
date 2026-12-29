-- Historical snapshots have no verified amount. Never infer it from the order price.
ALTER TABLE live_executions ADD COLUMN filled_amount_krw bigint
    CHECK (filled_amount_krw IS NULL OR (filled > 0 AND filled_amount_krw >= filled));
