-- Each row is a confirmed cumulative snapshot, never a synthetic fill at the limit price.
-- The alert lives in the same row so a committed advance cannot lose its delivery request.
CREATE TABLE live_executions (
    order_id uuid NOT NULL REFERENCES live_orders(id),
    sequence_no bigint GENERATED ALWAYS AS IDENTITY,
    filled bigint NOT NULL CHECK (filled >= 0),
    remaining bigint NOT NULL CHECK (remaining >= 0),
    canceled bigint NOT NULL CHECK (canceled >= 0),
    rejected bigint NOT NULL CHECK (rejected >= 0),
    state varchar(20) NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    alert_kind varchar(12),
    delivered_at timestamptz,
    PRIMARY KEY (order_id, sequence_no),
    UNIQUE (order_id, remaining),
    CHECK (state = CASE
        WHEN rejected > 0 THEN 'REJECTED'
        WHEN remaining > 0 AND filled > 0 THEN 'PARTIALLY_FILLED'
        WHEN remaining > 0 THEN 'OPEN'
        WHEN canceled > 0 THEN 'CANCELED'
        ELSE 'FILLED' END),
    CHECK (rejected = 0 OR (filled = 0 AND remaining = 0 AND canceled = 0)),
    CHECK (filled + remaining + canceled + rejected > 0),
    CHECK ((alert_kind IS NULL AND delivered_at IS NULL)
        OR (alert_kind IS NOT NULL AND ((alert_kind = 'FILL' AND filled > 0)
            OR (alert_kind = 'REJECTION' AND rejected > 0))))
);
CREATE UNIQUE INDEX live_execution_fill_keys ON live_executions(order_id, filled)
    WHERE alert_kind = 'FILL';
CREATE INDEX live_execution_pending ON live_executions(order_id, sequence_no)
    WHERE alert_kind IS NOT NULL AND delivered_at IS NULL;

-- Identical same-second messages are ambiguous. Keep one observation and reconcile via daily totals.
CREATE TABLE live_execution_notices (
    order_id uuid NOT NULL REFERENCES live_orders(id),
    sequence_no bigint GENERATED ALWAYS AS IDENTITY,
    receipt_code varchar(2) NOT NULL CHECK (receipt_code ~ '^[0-9]{0,2}$'),
    event_type varchar(12) NOT NULL CHECK (event_type IN ('RECEIVED','CONFIRMED','REJECTED','FILL','UNKNOWN')),
    notice_time time(0) NOT NULL,
    quantity bigint NOT NULL,
    price bigint,
    PRIMARY KEY (order_id, sequence_no),
    CHECK ((event_type = 'FILL' AND quantity > 0 AND price IS NOT NULL AND price > 0)
        OR (event_type <> 'FILL' AND quantity = 0 AND price IS NULL))
);
CREATE UNIQUE INDEX live_execution_notice_keys ON live_execution_notices
    (order_id, receipt_code, event_type, notice_time, quantity, COALESCE(price, 0));
