CREATE TABLE `api_keys` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint NOT NULL,
  `name` varchar(64) NOT NULL,
  `key_hash` char(64) NOT NULL,
  `key_hint` varchar(20) NOT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'ACTIVE',
  `expires_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `last_used_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_api_keys_hash` (`key_hash`),
  KEY `idx_api_keys_user` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `model_pricing` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `model_id` bigint NOT NULL,
  `input_per_million` decimal(24,12) NOT NULL,
  `output_per_million` decimal(24,12) NOT NULL,
  `effective_from` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `created_by` bigint DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_pricing_model_effective` (`model_id`,`effective_from`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `model_routes` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `model_id` bigint NOT NULL,
  `provider_id` bigint NOT NULL,
  `upstream_model` varchar(64) NOT NULL,
  `priority` int NOT NULL DEFAULT '100',
  `cost_input_per_million` decimal(24,12) DEFAULT NULL,
  `cost_output_per_million` decimal(24,12) DEFAULT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'ACTIVE',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_routes_model_provider` (`model_id`,`provider_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `models` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `name` varchar(64) NOT NULL,
  `max_output_tokens` int NOT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'ACTIVE',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_models_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `providers` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `name` varchar(64) NOT NULL,
  `base_url` varchar(255) NOT NULL,
  `api_key` varchar(255) DEFAULT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'ACTIVE',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_providers_name` (`name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `requests` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `request_id` char(26) NOT NULL,
  `user_id` bigint NOT NULL,
  `api_key_id` bigint NOT NULL,
  `model_id` bigint DEFAULT NULL,
  `pricing_id` bigint DEFAULT NULL,
  `input_bytes` int DEFAULT NULL,
  `max_output_tokens` int DEFAULT NULL,
  `is_stream` tinyint(1) NOT NULL DEFAULT '0',
  `idempotency_key` varchar(64) DEFAULT NULL,
  `hold_amount` decimal(24,12) NOT NULL,
  `est_prompt_tokens` int DEFAULT NULL,
  `delivered_tokens` int DEFAULT NULL,
  `usage_source` varchar(16) DEFAULT NULL,
  `state` varchar(16) NOT NULL,
  `state_reason` varchar(64) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `first_content_at` datetime(3) DEFAULT NULL,
  `last_checkpoint_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_requests_request_id` (`request_id`),
  UNIQUE KEY `uk_requests_idem` (`api_key_id`,`idempotency_key`),
  KEY `idx_requests_user` (`user_id`,`created_at`),
  KEY `idx_requests_state` (`state`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `upstream_attempts` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `attempt_id` char(26) NOT NULL,
  `request_id` char(26) NOT NULL,
  `attempt_no` int NOT NULL,
  `route_id` bigint NOT NULL,
  `provider_id` bigint NOT NULL,
  `upstream_model` varchar(64) NOT NULL,
  `state` varchar(16) NOT NULL,
  `http_status` int DEFAULT NULL,
  `error_type` varchar(32) DEFAULT NULL,
  `error_message` varchar(500) DEFAULT NULL,
  `provider_response_id` varchar(128) DEFAULT NULL,
  `prompt_tokens` int DEFAULT NULL,
  `completion_tokens` int DEFAULT NULL,
  `cost` decimal(24,12) DEFAULT NULL,
  `started_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `ended_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_attempts_attempt_id` (`attempt_id`),
  UNIQUE KEY `uk_attempts_request_no` (`request_id`,`attempt_no`),
  KEY `idx_attempts_state` (`state`,`started_at`),
  KEY `idx_attempts_provider` (`provider_id`,`started_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `user_wallets` (
  `user_id` bigint NOT NULL,
  `balance` decimal(24,12) NOT NULL DEFAULT '0.000000000000',
  `reserved` decimal(24,12) NOT NULL DEFAULT '0.000000000000',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`user_id`),
  CONSTRAINT `chk_wallets_balance` CHECK ((`balance` >= 0)),
  CONSTRAINT `chk_wallets_reserved` CHECK ((`reserved` >= 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `users` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `username` varchar(64) NOT NULL,
  `role` varchar(16) NOT NULL DEFAULT 'MEMBER',
  `status` varchar(16) NOT NULL DEFAULT 'ACTIVE',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_users_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE `wallet_ledger` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint NOT NULL,
  `entry_type` varchar(16) NOT NULL,
  `amount` decimal(24,12) NOT NULL,
  `idem_key` varchar(80) NOT NULL,
  `note` varchar(200) DEFAULT NULL,
  `created_by` bigint DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ledger_idem_key` (`idem_key`),
  KEY `idx_ledger_user_id` (`user_id`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
