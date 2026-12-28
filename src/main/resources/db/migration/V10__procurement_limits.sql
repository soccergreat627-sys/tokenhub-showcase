-- Independent of member credit. A commitment is a conservative routing budget, not an invoice.
CREATE TABLE procurement_days (
    provider_id BIGINT NOT NULL,
    budget_day DATE NOT NULL,
    daily_cap DECIMAL(24,12) NOT NULL,
    committed DECIMAL(24,12) NOT NULL DEFAULT 0,
    PRIMARY KEY (provider_id, budget_day),
    INDEX idx_procurement_day (budget_day),
    CHECK (committed >= 0 AND committed <= daily_cap AND daily_cap > 0)
) ENGINE=InnoDB;

CREATE TABLE procurement_commitments (
    attempt_id CHAR(26) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    budget_day DATE NOT NULL,
    exposure DECIMAL(24,12) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX idx_spend_day (provider_id, budget_day),
    CHECK (exposure >= 0)
) ENGINE=InnoDB;
