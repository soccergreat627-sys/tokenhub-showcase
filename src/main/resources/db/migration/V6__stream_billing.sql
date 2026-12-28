-- Keep the original delivery/checkpoint counts. NULL on pre-V6 and reported orders.
ALTER TABLE requests
    ADD COLUMN billed_input_tokens INT NULL,
    ADD COLUMN billed_output_tokens INT NULL,
    ADD CONSTRAINT chk_estimated_units CHECK (
        (billed_input_tokens IS NULL AND billed_output_tokens IS NULL) OR
        (billed_input_tokens IS NOT NULL AND billed_output_tokens IS NOT NULL AND
         billed_input_tokens = 0 AND billed_output_tokens > 0 AND
         billed_output_tokens <= delivered_tokens AND billed_output_tokens <= max_output_tokens)
    );
