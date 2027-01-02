-- Requested versions are append-only. A later revision can supersede a pending increase.
CREATE TABLE loss_limit_policies (
    broker_account_id BIGINT NOT NULL REFERENCES broker_accounts(id),
    version BIGINT NOT NULL CHECK (version > 0),
    limit_krw BIGINT NOT NULL CHECK (limit_krw > 0),
    changed_at TIMESTAMPTZ NOT NULL,
    effective_at TIMESTAMPTZ NOT NULL CHECK (effective_at >= changed_at),
    PRIMARY KEY (broker_account_id, version)
);

CREATE TRIGGER loss_limit_policy_account BEFORE INSERT OR UPDATE ON loss_limit_policies
FOR EACH ROW EXECUTE FUNCTION check_trading_history_account();

-- Each observation belongs to the version in effect at the time of collection.
CREATE TABLE loss_limit_observations (
    broker_account_id BIGINT NOT NULL,
    policy_version BIGINT NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    used_loss_krw NUMERIC NOT NULL CHECK (used_loss_krw >= 0 AND used_loss_krw < 'Infinity'::numeric),
    basis TEXT NOT NULL CHECK (basis = 'ORDER_GROSS_LOSS_V1'),
    PRIMARY KEY (broker_account_id, observed_at),
    FOREIGN KEY (broker_account_id, policy_version) REFERENCES loss_limit_policies(broker_account_id, version)
);

CREATE TRIGGER loss_limit_observation_account BEFORE INSERT OR UPDATE ON loss_limit_observations
FOR EACH ROW EXECUTE FUNCTION check_trading_history_account();
