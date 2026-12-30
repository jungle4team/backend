-- Cancel an existing broker receipt without inventing a local cash order or changing buy usage.
CREATE TABLE live_receipt_cancels (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id),
    account_id bigint NOT NULL REFERENCES broker_accounts(id),
    trading_day date NOT NULL,
    client_order_id uuid NOT NULL,
    original_client_id uuid,
    original_no varchar(10) NOT NULL CHECK (original_no ~ '^[0-9]{10}$' AND original_no <> '0000000000'),
    branch varchar(5) NOT NULL CHECK (branch ~ '^[0-9]{5}$' AND branch <> '00000'),
    venue varchar(3) NOT NULL CHECK (venue IN ('KRX','NXT','SOR')),
    symbol varchar(6) NOT NULL CHECK (symbol ~ '^[0-9A-Z]{6}$'),
    side varchar(4) NOT NULL CHECK (side IN ('BUY','SELL')),
    price bigint NOT NULL CHECK (price >= 0),
    original_qty bigint NOT NULL CHECK (original_qty > 0),
    remaining bigint NOT NULL CHECK (remaining BETWEEN 1 AND original_qty),
    filled bigint NOT NULL CHECK (filled BETWEEN 0 AND original_qty - remaining),
    quantity bigint NOT NULL CHECK (quantity BETWEEN 1 AND remaining),
    created_at timestamptz NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('DRAFT','SUBMITTING','OPEN','CANCELED','REJECTED','UNKNOWN')),
    receipt_no varchar(10) CHECK (receipt_no ~ '^[0-9]{10}$' AND receipt_no <> original_no),
    receipt_branch varchar(5) CHECK (receipt_branch ~ '^[0-9]{5}$'),
    CHECK ((receipt_no IS NULL) = (receipt_branch IS NULL)),
    CHECK (state NOT IN ('OPEN','CANCELED') OR receipt_no IS NOT NULL),
    UNIQUE(account_id,client_order_id),
    UNIQUE(account_id,trading_day,receipt_branch,receipt_no)
);
CREATE TRIGGER live_receipt_cancel_owner BEFORE INSERT OR UPDATE OF user_id,account_id
    ON live_receipt_cancels FOR EACH ROW EXECUTE FUNCTION require_live_owner();
CREATE UNIQUE INDEX live_receipt_cancel_pending ON live_receipt_cancels(account_id,trading_day,branch,original_no)
    WHERE state IN ('SUBMITTING','UNKNOWN','OPEN');
