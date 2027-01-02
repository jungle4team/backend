-- One short-lived claim per internal broker account and Korean trading day.
-- Keep the last scan times after release to coalesce staggered schedulers.
CREATE TABLE live_reconciliation_leases (
    account_id bigint NOT NULL REFERENCES broker_accounts(id) ON DELETE CASCADE,
    trading_day date NOT NULL,
    owner uuid,
    expires_at timestamptz,
    last_scan timestamptz,
    last_audit timestamptz,
    PRIMARY KEY (account_id, trading_day),
    CHECK ((owner IS NULL) = (expires_at IS NULL))
);
