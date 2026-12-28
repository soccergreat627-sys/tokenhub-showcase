-- Existing streams have no replayable body. Opt in only at reservation on the new code.
ALTER TABLE requests ADD COLUMN replay_enabled TINYINT(1) NOT NULL DEFAULT 0,
    ADD INDEX ix_replay_expiry (replay_enabled, finished_at);

-- One ordered, encrypted page of events. No question, bearer token or upstream credentials.
CREATE TABLE stream_pages (
    request_id CHAR(26) NOT NULL,
    first_seq INT NOT NULL,
    last_seq INT NOT NULL,
    terminal TINYINT(1) NOT NULL,
    payload MEDIUMBLOB NOT NULL,
    PRIMARY KEY (request_id, first_seq),
    CONSTRAINT chk_stream_page CHECK (first_seq > 0 AND last_seq >= first_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
