-- Existing days retain the single ledger row and their original balance.
-- New sharded days allocate the existing daily budget across eight rows in one transaction.
ALTER TABLE procurement_days
    DROP PRIMARY KEY,
    ADD COLUMN lane TINYINT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN group_cap DECIMAL(24,12) NULL,
    ADD PRIMARY KEY (provider_id, budget_day, lane),
    ADD CONSTRAINT ck_budget_lane CHECK (
        (group_cap IS NULL AND lane = 0) OR
        (group_cap IS NOT NULL AND lane < 8 AND group_cap > daily_cap)
    );
