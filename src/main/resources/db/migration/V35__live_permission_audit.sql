-- No permission or operator is seeded. Use internal IDs only and follow account erasure.
CREATE TABLE live_permission_audit (
    revision bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    account_id bigint NOT NULL REFERENCES broker_accounts(id) ON DELETE CASCADE,
    trading_day date NOT NULL,
    actor name NOT NULL DEFAULT session_user,
    ticket varchar(64) NOT NULL,
    action varchar(12) NOT NULL CHECK (action IN ('ISSUE','REPLACE','LOCK','UNLOCK','REVOKE','BUDGET')),
    before_state jsonb NOT NULL,
    after_state jsonb NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX live_permission_versions ON live_permission_audit(user_id, trading_day, revision DESC);
CREATE INDEX live_permission_erasure ON live_permission_audit(account_id);
