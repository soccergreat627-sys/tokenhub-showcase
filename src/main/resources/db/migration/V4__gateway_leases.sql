CREATE TABLE gateway_instances (
    instance_id CHAR(26) PRIMARY KEY,
    expires_at DATETIME(3) NOT NULL,
    INDEX idx_instances_expiry(expires_at)
) ENGINE=InnoDB;
ALTER TABLE requests
    ADD COLUMN instance_id CHAR(26) NULL,
    ADD COLUMN slot_id CHAR(26) NULL,
    ADD INDEX idx_requests_owner(instance_id,state),
    ADD INDEX idx_requests_filter(state,id);
ALTER TABLE api_keys ADD COLUMN require_idempotency BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE providers ADD COLUMN generation BIGINT NOT NULL DEFAULT 0;
-- Pre-V2 failed requests did not return their idempotency keys.
UPDATE requests SET idempotency_key=NULL WHERE state='FAILED' AND idempotency_key IS NOT NULL;
