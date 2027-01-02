-- Alert ownership is a member, not a trading account. Keep the demo V7 ledger independent.
CREATE TABLE member_market_watches (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    scope text NOT NULL CHECK (scope IN ('SYMBOL','WATCHLIST')),
    symbol varchar(6) CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    condition_name text NOT NULL CHECK (condition_name IN ('AT_OR_ABOVE','AT_OR_BELOW','DROP_PERCENT','VOLUME_SPIKE')),
    target_price bigint,
    reference_price bigint,
    drop_percent numeric,
    volume_multiple numeric CHECK (volume_multiple > 0),
    min_amount bigint CHECK (min_amount >= 0),
    cooldown_seconds int NOT NULL CHECK (cooldown_seconds BETWEEN 1 AND 86400),
    active boolean NOT NULL DEFAULT true,
    armed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((scope='SYMBOL') = (symbol IS NOT NULL)),
    CHECK ((volume_multiple IS NULL) = (min_amount IS NULL)),
    CHECK (condition_name <> 'VOLUME_SPIKE' OR volume_multiple IS NOT NULL)
);
CREATE INDEX member_watches_owner ON member_market_watches(user_id, symbol);
CREATE TABLE member_market_notices (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    alert_ids uuid[] NOT NULL,
    symbol varchar(6) NOT NULL,
    price bigint NOT NULL,
    minute_at timestamptz NOT NULL,
    volume bigint,
    volume_ratio numeric,
    amount bigint,
    created_at timestamptz NOT NULL,
    next_allowed_at timestamptz NOT NULL,
    read_at timestamptz
);
CREATE INDEX member_notices_owner ON member_market_notices(user_id, id);
CREATE INDEX member_notices_cooldown ON member_market_notices(user_id, symbol, id DESC);
