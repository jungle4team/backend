-- The account and user IDs are internal references. No broker credentials or request payloads.
CREATE TABLE live_orders (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL CHECK (user_id > 0),
    account_id bigint NOT NULL CHECK (account_id > 0),
    client_order_id uuid NOT NULL,
    trading_day date NOT NULL,
    symbol varchar(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    side varchar(4) NOT NULL CHECK (side IN ('BUY', 'SELL')),
    quantity bigint NOT NULL CHECK (quantity > 0),
    limit_price bigint NOT NULL CHECK (limit_price > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- Preserve draft identity across PostgreSQL's microsecond timestamp boundary.
    created_submicro smallint NOT NULL DEFAULT 0 CHECK (created_submicro BETWEEN 0 AND 999),
    state varchar(20) NOT NULL CHECK (state IN
        ('DRAFT','SUBMITTING','UNKNOWN','OPEN','PARTIALLY_FILLED','FILLED','CANCELED','REJECTED')),
    broker_branch varchar(5) CHECK (broker_branch ~ '^[0-9]{5}$' AND broker_branch <> '00000'),
    broker_order_no varchar(10) CHECK (broker_order_no ~ '^[0-9]{10}$' AND broker_order_no <> '0000000000'),
    rejection_code varchar(32),
    UNIQUE (account_id, client_order_id),
    UNIQUE (account_id, trading_day, broker_branch, broker_order_no),
    CHECK ((broker_branch IS NULL) = (broker_order_no IS NULL)),
    CHECK (state NOT IN ('OPEN','PARTIALLY_FILLED','FILLED','CANCELED') OR broker_branch IS NOT NULL),
    CHECK (state = 'REJECTED' OR rejection_code IS NULL)
);

CREATE INDEX live_orders_buy_usage ON live_orders(user_id, trading_day)
    WHERE side='BUY' AND state NOT IN ('DRAFT','REJECTED');

CREATE TABLE live_order_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES live_orders(id),
    event_type varchar(32) NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- One row per user and KST trading day serializes spending across all accounts and symbols.
CREATE TABLE live_buy_limits (
    user_id bigint NOT NULL CHECK (user_id > 0),
    trading_day date NOT NULL,
    per_order bigint NOT NULL CHECK (per_order >= 0),
    daily_amount bigint NOT NULL CHECK (daily_amount >= 0),
    daily_orders bigint NOT NULL CHECK (daily_orders >= 0),
    loss_limit_reached boolean NOT NULL,
    PRIMARY KEY (user_id, trading_day)
);

CREATE TABLE live_buy_blocks (
    user_id bigint NOT NULL,
    trading_day date NOT NULL,
    symbol varchar(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    PRIMARY KEY (user_id, trading_day, symbol),
    FOREIGN KEY (user_id, trading_day) REFERENCES live_buy_limits(user_id, trading_day)
);

CREATE TABLE live_order_alerts (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES live_orders(id),
    kind varchar(12) NOT NULL CHECK (kind IN ('FILL','REJECTION')),
    cumulative bigint NOT NULL CHECK (cumulative >= 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    read_at timestamptz,
    UNIQUE (order_id, kind, cumulative)
);
CREATE INDEX live_orders_owner ON live_orders(user_id, account_id, created_at);
