-- Preserve the intent across review, restart and confirmation. A partial fill still holds the slot.
ALTER TABLE live_orders ADD COLUMN sell_all boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT live_sell_all_cash_only CHECK (
        NOT sell_all OR (side='SELL' AND action_kind IN ('LIMIT','MARKET') AND original_id IS NULL)
    );
CREATE UNIQUE INDEX live_sell_all_in_flight ON live_orders (account_id, trading_day, symbol)
    WHERE sell_all AND state IN ('SUBMITTING','UNKNOWN','OPEN','PARTIALLY_FILLED');
