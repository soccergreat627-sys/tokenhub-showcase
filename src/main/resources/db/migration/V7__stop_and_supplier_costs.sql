-- Old orders retain their original units. No historical customer balance is rewritten.
ALTER TABLE providers
    ADD COLUMN cancellation_mode VARCHAR(16) NOT NULL DEFAULT 'UNVERIFIED',
    ADD COLUMN input_meter VARCHAR(16) NOT NULL DEFAULT 'CONSERVATIVE',
    ADD CONSTRAINT chk_cancel_mode CHECK (cancellation_mode IN ('UNVERIFIED','DISCONNECT','UNSUPPORTED')),
    ADD CONSTRAINT chk_input_meter CHECK (input_meter IN ('CONSERVATIVE','MOCK_UTF8'));

ALTER TABLE requests
    DROP CHECK chk_estimated_units,
    ADD COLUMN stop_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD UNIQUE KEY uk_stop_ref(user_id,stop_ref),
    ADD COLUMN estimate_rule VARCHAR(24) NULL,
    ADD CONSTRAINT chk_billed_units_v7 CHECK (
        (billed_input_tokens IS NULL AND billed_output_tokens IS NULL AND estimate_rule IS NULL) OR
        (billed_input_tokens IS NOT NULL AND billed_output_tokens IS NOT NULL
         AND billed_input_tokens >= 0 AND billed_output_tokens > 0
         AND delivered_tokens IS NOT NULL AND billed_output_tokens <= delivered_tokens
         AND max_output_tokens IS NOT NULL AND billed_output_tokens <= max_output_tokens
         AND (billed_input_tokens = 0 OR
             (coalesce(state_reason,'') IN ('CLIENT_STOP','CLIENT_GONE')
              AND coalesce(estimate_rule,'') IN ('STOP_TEXT','STOP_MOCK')
              AND input_bytes IS NOT NULL AND billed_input_tokens <= input_bytes)))
    );

-- NULL cancellation_mode identifies pre-V7 attempts with no immutable procurement quote.
ALTER TABLE upstream_attempts
    ADD COLUMN cancellation_mode VARCHAR(16) NULL,
    ADD COLUMN input_meter VARCHAR(16) NULL,
    ADD COLUMN quoted_input DECIMAL(24,12) NULL,
    ADD COLUMN quoted_output DECIMAL(24,12) NULL;

CREATE TABLE provider_statements (
    attempt_id CHAR(26) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci PRIMARY KEY,
    prompt_tokens INT NOT NULL,
    completion_tokens INT NOT NULL,
    amount DECIMAL(24,12) NOT NULL,
    basis VARCHAR(16) NOT NULL,
    recorded_by BIGINT NOT NULL,
    recorded_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (prompt_tokens >= 0 AND completion_tokens >= 0 AND amount >= 0),
    CHECK (basis IN ('INVOICE','QUOTED_USAGE'))
) ENGINE=InnoDB;
