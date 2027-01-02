-- symbols.txt has no ISIN. Keep unclassified seed rows ineligible for live orders.
ALTER TABLE stocks ADD COLUMN kiwoom_group text CHECK (kiwoom_group IN ('KOSPI','KOSDAQ','ETF','ETN'));
ALTER TABLE stocks ALTER COLUMN isin DROP NOT NULL;
ALTER TABLE stocks ADD CONSTRAINT require_verified_isin CHECK (
    isin IS NOT NULL OR (kiwoom_group IS NOT NULL AND stock_type = 'OTHER' AND sector_id IS NULL)
);
