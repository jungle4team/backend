-- A statement covers (previous snapshot fetched_at, current snapshot fetched_at].
-- NULL expected_entries means that the source has not confirmed full coverage.
CREATE TABLE cash_flow_windows (
    broker_account_id BIGINT NOT NULL,
    trading_date DATE NOT NULL,
    previous_trading_date DATE NOT NULL CHECK (previous_trading_date < trading_date),
    start_exclusive TIMESTAMPTZ NOT NULL,
    end_inclusive TIMESTAMPTZ NOT NULL CHECK (end_inclusive > start_exclusive),
    expected_entries INTEGER CHECK (expected_entries >= 0),
    checked_at TIMESTAMPTZ NOT NULL CHECK (checked_at >= end_inclusive),
    PRIMARY KEY (broker_account_id, trading_date),
    FOREIGN KEY (broker_account_id, previous_trading_date)
        REFERENCES asset_snapshots(broker_account_id, trading_date),
    FOREIGN KEY (broker_account_id, trading_date)
        REFERENCES asset_snapshots(broker_account_id, trading_date)
);

CREATE TABLE cash_flow_entries (
    broker_account_id BIGINT NOT NULL,
    trading_date DATE NOT NULL,
    transfer_ref VARCHAR(128) NOT NULL CHECK (btrim(transfer_ref) <> ''),
    occurred_at TIMESTAMPTZ NOT NULL,
    direction VARCHAR(10) NOT NULL CHECK (direction IN ('DEPOSIT', 'WITHDRAWAL')),
    amount_krw NUMERIC(24,4) NOT NULL CHECK (amount_krw > 0 AND amount_krw <> 'NaN'::numeric),
    PRIMARY KEY (broker_account_id, transfer_ref),
    FOREIGN KEY (broker_account_id, trading_date)
        REFERENCES cash_flow_windows(broker_account_id, trading_date) ON DELETE CASCADE
);

CREATE INDEX cash_flow_entries_by_window ON cash_flow_entries (broker_account_id, trading_date);

-- Reuse V25's active live account guard for both tables.
CREATE TRIGGER cash_flow_window_account BEFORE INSERT OR UPDATE ON cash_flow_windows
FOR EACH ROW EXECUTE FUNCTION check_trading_history_account();

CREATE TRIGGER cash_flow_entry_account BEFORE INSERT OR UPDATE ON cash_flow_entries
FOR EACH ROW EXECUTE FUNCTION check_trading_history_account();
