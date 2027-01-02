-- One logical KRX feed. The latest connection fences off obsolete writers.
CREATE SEQUENCE kiwoom_feed_ids;
CREATE TABLE kiwoom_cursor (
    collector text PRIMARY KEY,
    session_us bigint NOT NULL CHECK (session_us > 0),
    feed_id bigint NOT NULL UNIQUE,
    ack bigint NOT NULL DEFAULT 0 CHECK (ack >= 0)
);
-- Only the durable cursor and the derived minute bars belong in PostgreSQL.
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
