CREATE TABLE pack_sales (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  title VARCHAR(60) NOT NULL,
  credit DECIMAL(24,12) NOT NULL CHECK (credit > 0),
  stock INT NOT NULL CHECK (stock > 0),
  remaining INT NOT NULL,
  CHECK (remaining >= 0 AND remaining <= stock),
  starts_at DATETIME(3) NOT NULL,
  ends_at DATETIME(3) NOT NULL,
  CHECK (ends_at > starts_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- The order is also the durable outbox. Until the wallet is credited, retry publication.
CREATE TABLE pack_orders (
  id CHAR(26) PRIMARY KEY,
  sale_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  credited_at DATETIME(3),
  next_send DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  sends INT NOT NULL DEFAULT 0,
  UNIQUE KEY one_per_user(sale_id,user_id),
  KEY pending(credited_at,next_send),
  KEY member_orders(user_id,created_at),
  FOREIGN KEY (sale_id) REFERENCES pack_sales(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE console_accounts (
  user_id BIGINT PRIMARY KEY,
  password_hash VARCHAR(180) NOT NULL,
  revision BIGINT NOT NULL DEFAULT 1
) ENGINE=InnoDB;
ALTER TABLE requests MODIFY idempotency_key VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
