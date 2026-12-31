CREATE TABLE asset_snapshots (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    broker_account_id BIGINT NOT NULL REFERENCES broker_accounts(id),
    trading_date DATE NOT NULL,
    total_assets_krw NUMERIC(24,4) NOT NULL,
    net_assets_krw NUMERIC(24,4),
    deposit_krw NUMERIC(24,4) NOT NULL,
    d2_estimated_deposit_krw NUMERIC(24,4) NOT NULL,
    holdings_value_krw NUMERIC(24,4) NOT NULL CHECK (holdings_value_krw >= 0),
    purchase_amount_krw NUMERIC(24,4) NOT NULL CHECK (purchase_amount_krw >= 0),
    evaluation_pnl_krw NUMERIC(24,4) NOT NULL,
    valuation_at TIMESTAMPTZ,
    fetched_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CONFIRMED', 'MISMATCH')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (broker_account_id, trading_date),
    CHECK (valuation_at IS NULL OR valuation_at <= fetched_at)
);

-- Reject legacy mock accounts and serialize writes with disconnection.
CREATE FUNCTION check_asset_snapshot_account() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    PERFORM 1 FROM broker_accounts
    WHERE id = NEW.broker_account_id AND broker = 'KIS' AND NOT is_mock AND disconnected_at IS NULL
    FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'An active live account is required for asset snapshots' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        NEW.updated_at := clock_timestamp();
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER asset_snapshot_account BEFORE INSERT OR UPDATE ON asset_snapshots
FOR EACH ROW EXECUTE FUNCTION check_asset_snapshot_account();

CREATE TABLE asset_snapshot_positions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    asset_snapshot_id BIGINT NOT NULL REFERENCES asset_snapshots(id),
    stock_id BIGINT REFERENCES stocks(id),
    symbol VARCHAR(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    quantity BIGINT NOT NULL CHECK (quantity > 0),
    average_price_krw NUMERIC(24,8) NOT NULL CHECK (average_price_krw > 0),
    purchase_amount_krw NUMERIC(24,4) NOT NULL CHECK (purchase_amount_krw >= 0),
    valuation_price_krw NUMERIC(24,8) NOT NULL CHECK (valuation_price_krw > 0),
    evaluation_amount_krw NUMERIC(24,4) NOT NULL CHECK (evaluation_amount_krw >= 0),
    evaluation_pnl_krw NUMERIC(24,4) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (asset_snapshot_id, symbol)
);

CREATE INDEX asset_snapshot_positions_stock_idx ON asset_snapshot_positions(stock_id);

-- Validate the symbol at capture time without rewriting history on a catalog update.
CREATE FUNCTION check_asset_snapshot_stock() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    PERFORM 1 FROM stocks WHERE id = NEW.stock_id AND symbol = NEW.symbol FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Snapshot symbol does not match stock' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER asset_snapshot_stock BEFORE INSERT OR UPDATE OF stock_id, symbol ON asset_snapshot_positions
FOR EACH ROW WHEN (NEW.stock_id IS NOT NULL) EXECUTE FUNCTION check_asset_snapshot_stock();
