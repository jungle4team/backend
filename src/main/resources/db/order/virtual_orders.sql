CREATE TABLE virtual_orders (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL CHECK (user_id > 0),
    account_id uuid NOT NULL,
    client_order_id uuid NOT NULL,
    symbol varchar(6) NOT NULL,
    trading_day date NOT NULL,
    side varchar(4) NOT NULL CHECK (side IN ('BUY','SELL')),
    limit_price bigint NOT NULL CHECK (limit_price > 0),
    quantity bigint NOT NULL CHECK (quantity > 0),
    projected_weight_percent numeric(5,2) CHECK (projected_weight_percent BETWEEN 0 AND 100),
    expires_at timestamptz NOT NULL,
    state varchar(20) NOT NULL CHECK (state IN ('DRAFT','SUBMITTING','UNKNOWN','OPEN','PARTIALLY_FILLED','FILLED','CANCELED','REJECTED')),
    cancel_pending boolean NOT NULL DEFAULT false,
    received_at varchar(40),
    rejection varchar(40),
    UNIQUE(account_id, client_order_id),
    CHECK ((state = 'REJECTED') = (rejection IS NOT NULL)),
    CHECK ((state IN ('DRAFT','SUBMITTING','UNKNOWN')) = (received_at IS NULL))
);

CREATE TABLE virtual_executions (
    order_id uuid NOT NULL REFERENCES virtual_orders(id),
    execution_id text NOT NULL,
    sequence_no integer NOT NULL CHECK (sequence_no >= 0),
    price bigint NOT NULL CHECK (price > 0),
    quantity bigint NOT NULL CHECK (quantity > 0),
    traded_at varchar(40) NOT NULL,
    PRIMARY KEY(order_id, execution_id),
    UNIQUE(order_id, sequence_no)
);

CREATE TABLE virtual_order_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES virtual_orders(id),
    event_type varchar(32) NOT NULL,
    reason_code varchar(32),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
