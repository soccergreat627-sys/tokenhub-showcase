-- The stop CAS and its time use the same database clock on every gateway.
ALTER TABLE requests ADD COLUMN stop_at DATETIME(6) NULL;
