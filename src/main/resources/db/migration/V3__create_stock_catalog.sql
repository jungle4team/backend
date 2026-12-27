CREATE TABLE sectors (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(100) NOT NULL
);

CREATE TABLE stocks (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    market VARCHAR(10) NOT NULL CHECK (market IN ('KOSPI', 'KOSDAQ')),
    symbol VARCHAR(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    isin VARCHAR(12) NOT NULL,
    name VARCHAR(160) NOT NULL CHECK (btrim(name) <> ''),
    stock_type VARCHAR(16) NOT NULL CHECK (stock_type IN ('COMMON', 'PREFERRED', 'ETF', 'REIT', 'OTHER')),
    currency VARCHAR(3) NOT NULL DEFAULT 'KRW' CHECK (currency = 'KRW'),
    sector_id BIGINT REFERENCES sectors(id),
    sector_source_symbol VARCHAR(6),
    sector_basis VARCHAR(32),
    sector_needs_review BOOLEAN NOT NULL DEFAULT false,
    sector_as_of DATE,
    is_active BOOLEAN NOT NULL DEFAULT true,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (market, symbol),
    CHECK (stock_type <> 'ETF' OR sector_id IS NULL),
    CHECK ((sector_id IS NULL AND sector_source_symbol IS NULL AND sector_basis IS NULL AND sector_as_of IS NULL)
        OR (sector_id IS NOT NULL AND sector_source_symbol IS NOT NULL AND sector_basis IS NOT NULL AND sector_as_of IS NOT NULL))
);

CREATE INDEX stocks_sector_idx ON stocks (sector_id) WHERE is_active;

CREATE TABLE stock_master_syncs (
    market VARCHAR(10) PRIMARY KEY CHECK (market IN ('KOSPI', 'KOSDAQ')),
    source_date DATE NOT NULL,
    synced_at TIMESTAMPTZ NOT NULL
);
