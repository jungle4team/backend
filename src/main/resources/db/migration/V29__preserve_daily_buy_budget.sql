-- Member-level daily authorization must not refill when an account's journal is erased.
-- No account, order, instrument or credential identifiers are retained here.
ALTER TABLE live_buy_limits
    ADD COLUMN charged_amount bigint NOT NULL DEFAULT 0 CHECK (charged_amount >= 0),
    ADD COLUMN charged_orders bigint NOT NULL DEFAULT 0 CHECK (charged_orders >= 0);
