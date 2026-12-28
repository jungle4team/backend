-- Replay only. The server supplies room_id, audience and the owner, never the browser.
CREATE TABLE alert_watches (
    seq bigint GENERATED ALWAYS AS IDENTITY,
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL CHECK (user_id > 0),
    scope_id bigint NOT NULL CHECK (scope_id > 0),
    room_id uuid NOT NULL,
    audience text NOT NULL,
    trading_day date NOT NULL,
    symbol text NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    venue text NOT NULL CHECK (venue IN ('KRX','NXT','INTEGRATED')),
    condition text NOT NULL CHECK (condition IN ('AT_OR_ABOVE','AT_OR_BELOW','DROP_PERCENT')),
    target_price bigint,
    reference_price bigint,
    drop_percent numeric(4,2),
    order_id uuid NOT NULL UNIQUE,
    side text,
    limit_price bigint,
    quantity bigint,
    status text NOT NULL CHECK (status IN ('ACTIVE','PAUSED','CANCELED','TRIGGERED','OPEN','FILLED','REJECTED')),
    CHECK (CASE WHEN condition = 'DROP_PERCENT' THEN
        target_price IS NULL AND reference_price IS NOT NULL AND reference_price > 0
        AND drop_percent IS NOT NULL AND drop_percent > 0 AND drop_percent < 100
        ELSE target_price IS NOT NULL AND target_price > 0 AND reference_price IS NULL AND drop_percent IS NULL END),
    CHECK (CASE WHEN side IS NULL THEN limit_price IS NULL AND quantity IS NULL
        ELSE audience LIKE 'MOCK:%' AND venue = 'KRX' AND side IN ('BUY','SELL')
            AND limit_price IS NOT NULL AND limit_price > 0 AND quantity IS NOT NULL AND quantity > 0 END)
);
CREATE INDEX alert_watch_room ON alert_watches(user_id, scope_id, room_id, audience, trading_day, seq);
-- A claimed reservation with no receipt still blocks duplicate registration.
CREATE UNIQUE INDEX alert_watch_pending ON alert_watches(
    user_id, scope_id, room_id, audience, trading_day, symbol, venue, condition,
    coalesce(target_price,0), coalesce(reference_price,0), coalesce(drop_percent,0),
    coalesce(side,''), coalesce(limit_price,0), coalesce(quantity,0)
) WHERE status IN ('ACTIVE','PAUSED','OPEN') OR (status='TRIGGERED' AND side IS NOT NULL);

CREATE TABLE alert_notices (
    seq bigint GENERATED ALWAYS AS IDENTITY,
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL,
    scope_id bigint NOT NULL,
    room_id uuid NOT NULL,
    audience text NOT NULL,
    trading_day date NOT NULL,
    kind text NOT NULL CHECK (kind IN ('PRICE','EXECUTION','REJECTION')),
    symbol text NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    alert_id uuid REFERENCES alert_watches(id),
    order_id uuid,
    execution_id text,
    price bigint,
    quantity bigint,
    reason text,
    event_at timestamptz NOT NULL,
    read_at timestamptz,
    CHECK ((kind = 'PRICE') = (alert_id IS NOT NULL)),
    CHECK ((kind <> 'PRICE') = (order_id IS NOT NULL)),
    CHECK ((kind = 'EXECUTION') = (execution_id IS NOT NULL)),
    CHECK ((kind = 'REJECTION') = (reason IS NOT NULL))
);
CREATE INDEX alert_inbox ON alert_notices(user_id, scope_id, room_id, audience, trading_day, seq);
CREATE UNIQUE INDEX alert_single_price ON alert_notices(alert_id) WHERE kind='PRICE';
CREATE UNIQUE INDEX alert_order_event ON alert_notices(
    user_id, scope_id, room_id, audience, trading_day, order_id, kind, coalesce(execution_id,'')
) WHERE order_id IS NOT NULL;
