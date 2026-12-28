-- One immutable, full-refund order in a single currency. No merchant credentials here.
CREATE TABLE payment_orders (
    order_id CHAR(26) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    idem_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    product VARCHAR(16) NOT NULL,
    amount_minor INT NOT NULL CHECK (amount_minor > 0),
    currency CHAR(3) NOT NULL CHECK (currency='CNY'),
    credit DECIMAL(24,12) NOT NULL CHECK (credit > 0),
    payment_ref VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    state VARCHAR(20) NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY payment_idem(user_id, idem_key),
    UNIQUE KEY payment_external_ref(payment_ref),
    KEY payment_pending(state,updated_at),
    CHECK (state IN ('OPEN','PAID','REFUND_FIRST','REFUND_PENDING','REFUNDED')),
    CHECK ((state='OPEN')=(payment_ref IS NULL)),
    CHECK (credit * 100 = amount_minor)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE payment_events (
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    order_id CHAR(26) NOT NULL,
    payment_ref VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('PAID','REFUNDED','RETRY_REFUND')),
    amount_minor INT NOT NULL,
    currency CHAR(3) NOT NULL,
    actor_id BIGINT NOT NULL,
    prior_state VARCHAR(20) NOT NULL,
    result_state VARCHAR(20),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY payment_history(order_id,created_at),
    CONSTRAINT fk_payment_event_order FOREIGN KEY (order_id) REFERENCES payment_orders(order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
