-- Order ownership, symbol and fills stay in the order ledger.
CREATE TABLE trade_reasons (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL UNIQUE REFERENCES virtual_orders(id)
);

CREATE TABLE trade_reason_versions (
    reason_id uuid NOT NULL REFERENCES trade_reasons(id) ON DELETE CASCADE,
    version bigint NOT NULL CHECK (version > 0),
    goal text CHECK (goal IN ('장기 보유', '배당 수익', '단기 매매')),
    tags text[] NOT NULL DEFAULT '{}',
    memo varchar(300),
    saved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (reason_id, version),
    CHECK (cardinality(tags) <= 5 AND array_position(tags, NULL) IS NULL
           AND tags <@ ARRAY['실적 성장','주주환원','업황·테마','배당','저평가']),
    CHECK (memo IS NULL OR memo ~ '[^[:space:]]'),
    CHECK (cardinality(tags) > 0 OR memo IS NOT NULL)
);
