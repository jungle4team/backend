-- Historical candles restrict one collector and one symbol, then a date range.
CREATE INDEX kiwoom_minutes_symbol_days ON kiwoom_minutes (collector, symbol, trading_day, minute);
