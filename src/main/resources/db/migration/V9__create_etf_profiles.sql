CREATE TABLE etf_profiles (
    stock_id BIGINT PRIMARY KEY REFERENCES stocks(id) ON DELETE CASCADE,
    isin VARCHAR(12) NOT NULL,
    listing_name VARCHAR(160) NOT NULL,
    index_name VARCHAR(200) CHECK (btrim(index_name) <> ''),
    multiplier NUMERIC,
    asset_type VARCHAR(16) NOT NULL CHECK (asset_type IN ('EQUITY','BOND','COMMODITY','CURRENCY','MIXED','CASH','REIT','UNKNOWN')),
    region VARCHAR(16) NOT NULL CHECK (region ~ '^[A-Z_]{2,16}$'),
    strategy VARCHAR(24) NOT NULL CHECK (strategy IN ('STANDARD','LEVERAGED','INVERSE','INVERSE_LEVERAGED','ACTIVE','COVERED_CALL','UNKNOWN')),
    sector_id BIGINT REFERENCES sectors(id),
    basis VARCHAR(32) NOT NULL,
    needs_review BOOLEAN NOT NULL,
    as_of DATE,
    CHECK ((basis = 'UNMAPPED' AND needs_review AND index_name IS NULL AND multiplier IS NULL AND as_of IS NULL)
        OR (basis <> 'UNMAPPED' AND index_name IS NOT NULL AND multiplier IS NOT NULL AND as_of IS NOT NULL)),
    CHECK (sector_id IS NULL OR (asset_type = 'EQUITY' AND NOT needs_review))
);

CREATE INDEX etf_profiles_sector_idx ON etf_profiles(sector_id);
