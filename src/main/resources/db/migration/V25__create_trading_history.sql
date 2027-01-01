-- A completed day may have no rows. A missing day has never been fully collected.
CREATE TABLE trading_history_days (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    broker_account_id BIGINT NOT NULL REFERENCES broker_accounts(id),
    trading_day DATE NOT NULL,
    fetched_at TIMESTAMPTZ NOT NULL,
    checked_at TIMESTAMPTZ NOT NULL CHECK (checked_at >= fetched_at),
    is_current BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE UNIQUE INDEX trading_history_current_day
    ON trading_history_days (broker_account_id, trading_day) WHERE is_current;
CREATE INDEX trading_history_revisions ON trading_history_days (broker_account_id, trading_day, fetched_at);

CREATE FUNCTION check_trading_history_account() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    PERFORM 1 FROM broker_accounts
    WHERE id = NEW.broker_account_id AND broker = 'KIS' AND NOT is_mock AND disconnected_at IS NULL
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'An active live account is required for trading history' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trading_history_account BEFORE INSERT OR UPDATE ON trading_history_days
FOR EACH ROW EXECUTE FUNCTION check_trading_history_account();

-- Broker receipts are cumulative orders, including those placed outside this app.
CREATE TABLE broker_order_history (
    day_id BIGINT NOT NULL REFERENCES trading_history_days(id) ON DELETE CASCADE,
    branch VARCHAR(5) NOT NULL CHECK (branch = '' OR branch ~ '^[0-9]{5}$'),
    order_no TEXT NOT NULL,
    original_order_no TEXT,
    ordered_at TIMESTAMPTZ NOT NULL,
    symbol VARCHAR(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    venue TEXT CHECK (venue IN ('KRX', 'NXT', 'SOR')),
    division TEXT,
    name TEXT,
    side TEXT NOT NULL CHECK (side IN ('BUY','SELL')),
    order_type TEXT,
    status TEXT NOT NULL CHECK (status IN ('PENDING','PARTIALLY_FILLED','FILLED','CANCELLED','REJECTED','UNKNOWN')),
    order_price_krw NUMERIC NOT NULL CHECK (order_price_krw >= 0),
    quantity BIGINT NOT NULL CHECK (quantity > 0),
    filled_quantity BIGINT NOT NULL CHECK (filled_quantity BETWEEN 0 AND quantity),
    remaining_quantity BIGINT NOT NULL CHECK (remaining_quantity BETWEEN 0 AND quantity - filled_quantity),
    cancelled_quantity BIGINT NOT NULL CHECK (cancelled_quantity BETWEEN 0 AND quantity),
    rejected_quantity BIGINT NOT NULL CHECK (rejected_quantity BETWEEN 0 AND quantity),
    filled_amount_krw NUMERIC NOT NULL CHECK (filled_amount_krw >= 0),
    unfilled_amount_krw NUMERIC CHECK (unfilled_amount_krw >= 0),
    PRIMARY KEY (day_id, branch, order_no)
);

-- A trade total can cover several orders. Never join these amounts to individual fills.
CREATE TABLE broker_trade_profits (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    day_id BIGINT NOT NULL REFERENCES trading_history_days(id) ON DELETE CASCADE,
    symbol VARCHAR(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    name TEXT,
    trade_type TEXT NOT NULL,
    loan_date DATE,
    purchase_price_krw NUMERIC CHECK (purchase_price_krw >= 0),
    buy_quantity BIGINT NOT NULL CHECK (buy_quantity >= 0),
    buy_amount_krw BIGINT NOT NULL CHECK (buy_amount_krw >= 0),
    sell_price_krw NUMERIC CHECK (sell_price_krw >= 0),
    sell_quantity BIGINT NOT NULL CHECK (sell_quantity >= 0),
    sell_amount_krw BIGINT NOT NULL CHECK (sell_amount_krw >= 0),
    realized_profit_krw BIGINT,
    profit_rate_pct NUMERIC,
    fee_krw BIGINT CHECK (fee_krw >= 0),
    tax_krw BIGINT CHECK (tax_krw >= 0)
);

-- Missing loan dates still participate in uniqueness. Broker dates are finite calendar dates.
CREATE UNIQUE INDEX broker_trade_profits_key
    ON broker_trade_profits (day_id, symbol, trade_type, coalesce(loan_date, '-infinity'::date));
