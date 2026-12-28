-- UTC admission day. Scope 0 is the provider, positive scopes are member IDs (not API keys).
CREATE TABLE glm_stream_risk_days (
    provider_id BIGINT NOT NULL,
    budget_day DATE NOT NULL,
    scope_id BIGINT NOT NULL,
    daily_cap DECIMAL(24,12) NOT NULL,
    member_cap DECIMAL(24,12) NOT NULL,
    occupied DECIMAL(24,12) NOT NULL DEFAULT 0,
    PRIMARY KEY (provider_id,budget_day,scope_id),
    CHECK (scope_id >= 0 AND member_cap > 0 AND daily_cap >= member_cap),
    CHECK (occupied >= 0 AND occupied <= daily_cap)
) ENGINE=InnoDB;

-- One independently releasable hold for each supplier attempt. No member money moves here.
CREATE TABLE glm_stream_risk_holds (
    attempt_id CHAR(26) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    budget_day DATE NOT NULL,
    user_id BIGINT NOT NULL,
    exposure DECIMAL(24,12) NOT NULL,
    INDEX idx_glm_open (provider_id,budget_day,user_id),
    CHECK (user_id > 0 AND exposure > 0)
) ENGINE=InnoDB;
