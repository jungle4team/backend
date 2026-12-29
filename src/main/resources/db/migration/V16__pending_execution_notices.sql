-- A candidate is not an order mapping. Only bindReceipt can promote an observation.
CREATE TABLE live_pending_notices (
    candidate_id uuid NOT NULL REFERENCES live_orders(id) ON DELETE CASCADE,
    broker_branch varchar(5) NOT NULL CHECK (broker_branch ~ '^[0-9]{5}$' AND broker_branch <> '00000'),
    broker_order_no varchar(10) NOT NULL CHECK (broker_order_no ~ '^[0-9]{10}$' AND broker_order_no <> '0000000000'),
    receipt_code varchar(2) NOT NULL CHECK (receipt_code ~ '^[0-9]{0,2}$'),
    event_type varchar(12) NOT NULL CHECK (event_type IN ('RECEIVED','CONFIRMED','REJECTED','FILL','UNKNOWN')),
    notice_time time(0) NOT NULL,
    quantity bigint NOT NULL,
    price bigint,
    CHECK ((event_type = 'FILL' AND quantity > 0 AND price IS NOT NULL AND price > 0)
        OR (event_type <> 'FILL' AND quantity = 0 AND price IS NULL))
);
CREATE UNIQUE INDEX live_pending_notice_keys ON live_pending_notices
    (candidate_id, broker_branch, broker_order_no, receipt_code, event_type, notice_time, quantity, COALESCE(price, 0));
