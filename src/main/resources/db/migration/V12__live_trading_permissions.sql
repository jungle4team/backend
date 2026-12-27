-- No rows are seeded. Only server-managed settings can grant trading authority.
CREATE TABLE live_trading_permissions (
    user_id bigint NOT NULL,
    account_id bigint NOT NULL REFERENCES broker_accounts(id),
    trading_day date NOT NULL,
    locked boolean NOT NULL DEFAULT true,
    PRIMARY KEY (user_id, account_id, trading_day),
    FOREIGN KEY (user_id, trading_day) REFERENCES live_buy_limits(user_id, trading_day)
);
CREATE TRIGGER live_permission_owner BEFORE INSERT OR UPDATE OF account_id, user_id
    ON live_trading_permissions FOR EACH ROW EXECUTE FUNCTION require_live_owner();

CREATE TABLE live_symbol_limits (
    user_id bigint NOT NULL,
    account_id bigint NOT NULL,
    trading_day date NOT NULL,
    symbol varchar(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    max_quantity bigint NOT NULL CHECK (max_quantity > 0),
    PRIMARY KEY (user_id, account_id, trading_day, symbol),
    FOREIGN KEY (user_id, account_id, trading_day)
        REFERENCES live_trading_permissions(user_id, account_id, trading_day) ON DELETE CASCADE
);
