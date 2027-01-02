-- Evidence that the authenticated live KRX feed actually traded during confirmed regular hours.
-- A connection, a mock session or a backfill alone cannot establish an open day.
CREATE TABLE kiwoom_trading_days (
    collector text NOT NULL,
    trading_day date NOT NULL,
    observed_at timestamptz NOT NULL,
    session_us bigint NOT NULL,
    trade_seq bigint NOT NULL,
    PRIMARY KEY (collector, trading_day),
    CHECK ((observed_at AT TIME ZONE 'Asia/Seoul')::date = trading_day)
);
