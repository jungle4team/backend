-- Opt in per owner, account, trading day and symbol. Buy budgets remain shared.
ALTER TABLE live_symbol_limits ADD COLUMN nxt_enabled boolean NOT NULL DEFAULT false;
