-- Existing orders have no authenticated preview snapshot. Never infer one from a risk ceiling.
ALTER TABLE live_orders
    ADD COLUMN estimated_price bigint,
    ADD COLUMN projected_weight_percent numeric(5,2) CHECK (projected_weight_percent BETWEEN 0 AND 100),
    ADD CONSTRAINT live_order_preview_shape CHECK (
        (estimated_price IS NULL AND projected_weight_percent IS NULL)
        OR (estimated_price IS NOT NULL AND estimated_price > 0 AND action_kind <> 'CANCEL'
            AND (limit_price IS NULL OR estimated_price = limit_price)
            AND (market_risk_price IS NULL OR estimated_price <= market_risk_price))
    );
