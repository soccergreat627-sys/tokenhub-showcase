-- A stopped stream can be terminal for readers while its hold is still outstanding.
-- Keep all pre-migration rows and the constraints on estimates unchanged.
ALTER TABLE requests
    ADD COLUMN settle_by DATETIME(3) NULL,
    ADD INDEX idx_stop_due (state, state_reason, settle_by),
    DROP CHECK chk_billed_units_v7,
    ADD CONSTRAINT chk_billed_units_v14 CHECK (
      (coalesce(estimate_rule,'') NOT IN ('STOP_RECEIPT','STOP_STATEMENT','STOP_TOTAL') AND (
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
       AND ((coalesce(estimate_rule,'')='STOP_TOTAL' AND coalesce(usage_source,'')='ESTIMATED'
             AND billed_input_tokens IS NULL AND billed_output_tokens IS NULL) OR
            (coalesce(estimate_rule,'') IN ('STOP_RECEIPT','STOP_STATEMENT')
             AND coalesce(usage_source,'')='REPORTED' AND billed_input_tokens IS NOT NULL
             AND billed_input_tokens>=0 AND billed_output_tokens IS NOT NULL AND billed_output_tokens>=0
             AND max_output_tokens IS NOT NULL AND billed_output_tokens<=max_output_tokens)))
    );

-- Only this table's independently authorized evidence can settle an open hold.
-- Historical procurement imports never enqueue a customer debit.
CREATE TABLE stop_settlements (
    request_id CHAR(26) PRIMARY KEY,
    attempt_id CHAR(26) NOT NULL UNIQUE,
    fallback_input INT NOT NULL DEFAULT 0,
    fallback_output INT NOT NULL DEFAULT 0,
    evidence VARCHAR(16) NULL,
    total_tokens INT NULL,
    total_paid DECIMAL(24,12) NULL,
    confirmed_by BIGINT NULL,
    confirmed_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (fallback_input >= 0 AND fallback_output >= 0),
    CHECK (evidence IS NULL OR evidence IN ('RECEIPT','STATEMENT','TOTAL')),
    CHECK ((total_tokens IS NULL AND total_paid IS NULL) OR
           (coalesce(evidence,'')='TOTAL' AND total_tokens IS NOT NULL AND total_tokens>0
            AND total_paid IS NOT NULL AND total_paid>=0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
