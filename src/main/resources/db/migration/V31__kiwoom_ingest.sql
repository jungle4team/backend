-- One logical KRX feed. The latest connection fences off obsolete writers.
CREATE SEQUENCE kiwoom_feed_ids;
CREATE TABLE kiwoom_cursor (
    collector text PRIMARY KEY,
    session_us bigint NOT NULL CHECK (session_us > 0),
    feed_id bigint NOT NULL UNIQUE,
    ack bigint NOT NULL DEFAULT 0 CHECK (ack >= 0)
);
-- Preserve signed fields without expanding every book into a separate SQL row.
CREATE TABLE kiwoom_batches (
    collector text NOT NULL,
    session_us bigint NOT NULL,
    first_seq bigint NOT NULL,
    last_seq bigint NOT NULL CHECK (last_seq >= first_seq),
    received_at timestamptz NOT NULL DEFAULT now(),
    payload_gzip bytea NOT NULL,
    PRIMARY KEY (collector, session_us, first_seq)
);
CREATE TABLE kiwoom_minutes (
    collector text NOT NULL,
    trading_day date NOT NULL,
    symbol varchar(6) NOT NULL,
    minute time NOT NULL,
    first_key text COLLATE "C" NOT NULL,
    last_key text COLLATE "C" NOT NULL,
    open bigint NOT NULL,
    high bigint NOT NULL,
    low bigint NOT NULL,
    close bigint NOT NULL,
    volume bigint NOT NULL,
    trades bigint NOT NULL,
    PRIMARY KEY (collector, trading_day, symbol, minute)
);
