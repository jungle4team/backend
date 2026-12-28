CREATE TABLE minute_candles (
    symbol varchar(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    venue varchar(16) NOT NULL CHECK (venue IN ('KRX', 'NXT', 'INTEGRATED')),
    trading_day date NOT NULL,
    minute_start time NOT NULL CHECK (EXTRACT(SECOND FROM minute_start) = 0),
    open_price bigint NOT NULL,
    high_price bigint NOT NULL,
    low_price bigint NOT NULL CHECK (low_price > 0),
    close_price bigint NOT NULL,
    volume bigint NOT NULL CHECK (volume >= 0),
    state varchar(16) NOT NULL CHECK (state IN ('PROVISIONAL', 'CONFIRMED')),
    CHECK (low_price <= LEAST(open_price, close_price) AND high_price >= GREATEST(open_price, close_price)),
    PRIMARY KEY (symbol, venue, trading_day, minute_start)
);
