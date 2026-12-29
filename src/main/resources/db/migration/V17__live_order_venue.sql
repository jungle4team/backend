-- Before this migration the service routed all live orders to KRX.
ALTER TABLE live_orders ADD COLUMN venue varchar(3) NOT NULL DEFAULT 'KRX'
    CHECK (venue = 'KRX' OR (venue = 'NXT' AND action_kind = 'LIMIT' AND limit_price > 1));

-- A KRX change must never target a different venue.
ALTER TABLE live_orders ADD UNIQUE (id, venue);
ALTER TABLE live_orders ADD FOREIGN KEY (original_id, venue) REFERENCES live_orders (id, venue);
