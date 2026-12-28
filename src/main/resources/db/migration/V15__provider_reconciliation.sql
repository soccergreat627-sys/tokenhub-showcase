-- A GLM BPE count of the saved text is independent of the SSE fragment counter.
ALTER TABLE requests
    DROP CHECK chk_billed_units_v14,
    ADD CONSTRAINT chk_billed_units_v15 CHECK (
      (coalesce(estimate_rule,'') NOT IN ('STOP_RECEIPT','STOP_STATEMENT','STOP_TOTAL','STOP_BPE') AND (
        (billed_input_tokens IS NULL AND billed_output_tokens IS NULL AND estimate_rule IS NULL) OR
        (billed_input_tokens IS NOT NULL AND billed_output_tokens IS NOT NULL
         AND billed_input_tokens >= 0 AND billed_output_tokens > 0
         AND delivered_tokens IS NOT NULL AND billed_output_tokens <= delivered_tokens
         AND max_output_tokens IS NOT NULL AND billed_output_tokens <= max_output_tokens
         AND (billed_input_tokens = 0 OR
             (coalesce(state_reason,'') IN ('CLIENT_STOP','CLIENT_GONE')
              AND coalesce(estimate_rule,'') IN ('STOP_TEXT','STOP_MOCK')
              AND input_bytes IS NOT NULL AND billed_input_tokens <= input_bytes)))
      )) OR
      (state='SUCCEEDED' AND coalesce(state_reason,'')='CLIENT_STOP' AND is_stream=1
       AND ((coalesce(estimate_rule,'')='STOP_BPE' AND coalesce(usage_source,'')='ESTIMATED'
             AND billed_input_tokens IS NOT NULL AND billed_input_tokens>=0
             AND input_bytes IS NOT NULL AND billed_input_tokens<=input_bytes
             AND delivered_tokens IS NOT NULL AND delivered_tokens>0
             AND billed_output_tokens IS NOT NULL AND billed_output_tokens>0
             AND max_output_tokens IS NOT NULL AND billed_output_tokens<=max_output_tokens) OR
            (coalesce(estimate_rule,'')='STOP_TOTAL' AND coalesce(usage_source,'')='ESTIMATED'
             AND billed_input_tokens IS NULL AND billed_output_tokens IS NULL) OR
            (coalesce(estimate_rule,'') IN ('STOP_RECEIPT','STOP_STATEMENT')
             AND coalesce(usage_source,'')='REPORTED' AND billed_input_tokens IS NOT NULL
             AND billed_input_tokens>=0 AND billed_output_tokens IS NOT NULL AND billed_output_tokens>=0
             AND max_output_tokens IS NOT NULL AND billed_output_tokens<=max_output_tokens)))
    );

ALTER TABLE upstream_attempts ADD INDEX idx_audit_response (provider_response_id,provider_id);

ALTER TABLE stop_settlements
    ADD COLUMN audit_request_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL,
    ADD COLUMN audit_input INT NULL,
    ADD COLUMN audit_output INT NULL,
    ADD COLUMN audit_cached INT NULL,
    ADD COLUMN cached_input_price DECIMAL(24,6) NULL,
    ADD COLUMN glm_bpe BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT chk_audit_usage CHECK (
      (audit_request_id IS NULL AND audit_input IS NULL AND audit_output IS NULL AND audit_cached IS NULL)
      OR (audit_request_id IS NOT NULL AND coalesce(evidence,'')='STATEMENT'
          AND audit_input IS NOT NULL AND audit_input>=0 AND audit_output IS NOT NULL AND audit_output>0
          AND (audit_cached IS NULL OR audit_cached BETWEEN 0 AND audit_input))),
    ADD CONSTRAINT chk_cache_price CHECK (cached_input_price IS NULL OR cached_input_price>=0);

-- FlashX flat tariff only. Each immutable window is scoped to a dedicated supplier key.
CREATE TABLE glm_minutes (
    provider_id BIGINT NOT NULL,
    minute_epoch BIGINT NOT NULL,
    calls INT NOT NULL,
    total_tokens INT NOT NULL,
    total_paid DECIMAL(24,12) NOT NULL,
    known_tokens BIGINT NOT NULL,
    residual BIGINT NOT NULL,
    unresolved INT NOT NULL,
    mode VARCHAR(20) NOT NULL,
    unallocated BIGINT NOT NULL,
    recorded_by BIGINT NOT NULL,
    recorded_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(provider_id,minute_epoch),
    CHECK (calls>=unresolved AND unresolved>0 AND total_tokens>known_tokens AND known_tokens>=0),
    CHECK (mode IN ('EXACT_TOTAL','LATE_TOTAL','SIMULATION'))
) ENGINE=InnoDB;

-- Internal attribution only. No joins to any debit query.
CREATE TABLE glm_stop_allocations (
    attempt_id CHAR(26) PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    minute_epoch BIGINT NOT NULL,
    estimated_input INT NOT NULL,
    estimated_output INT NOT NULL,
    max_output INT NOT NULL,
    rate_weight BIGINT NOT NULL,
    equal_extra INT NOT NULL,
    capped_extra INT NOT NULL,
    weighted_extra INT NOT NULL,
    FOREIGN KEY(provider_id,minute_epoch) REFERENCES glm_minutes(provider_id,minute_epoch),
    CHECK (estimated_input>=0 AND estimated_output>0 AND rate_weight>=0 AND equal_extra>=0
        AND capped_extra BETWEEN 0 AND max_output-estimated_output
        AND weighted_extra BETWEEN 0 AND max_output-estimated_output)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
