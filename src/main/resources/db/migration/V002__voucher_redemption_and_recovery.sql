CREATE TABLE voucher_redemptions (
 id BINARY(16) NOT NULL PRIMARY KEY,
 voucher_id BINARY(16) NOT NULL,
 checkout_group_id BINARY(16) NOT NULL,
 order_id BINARY(16) NULL,
 user_id BINARY(16) NOT NULL,
 scope VARCHAR(16) NOT NULL,
 code_snapshot VARCHAR(32) NOT NULL,
 discount_amount BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL,
 redeemed_at DATETIME(6) NULL,
 released_at DATETIME(6) NULL,
 UNIQUE KEY uq_redemption_group (voucher_id,checkout_group_id),
 KEY ix_redemption_user (user_id,voucher_id,status),
 KEY ix_redemption_history (user_id,redeemed_at),
 CONSTRAINT fk_redemption_voucher FOREIGN KEY (voucher_id) REFERENCES vouchers(id),
 CONSTRAINT fk_redemption_group FOREIGN KEY (checkout_group_id) REFERENCES checkout_groups(id),
 CONSTRAINT ck_redemption_amount CHECK (discount_amount>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE checkout_voucher_allocations (
 checkout_group_id BINARY(16) NOT NULL,
 voucher_id BINARY(16) NOT NULL,
 order_id BINARY(16) NOT NULL,
 scope VARCHAR(16) NOT NULL,
 code_snapshot VARCHAR(32) NOT NULL,
 min_order BIGINT NOT NULL,
 discount_amount BIGINT NOT NULL,
 PRIMARY KEY (checkout_group_id,voucher_id,order_id),
 CONSTRAINT fk_allocation_order FOREIGN KEY (checkout_group_id,order_id) REFERENCES checkout_group_orders(checkout_group_id,order_id),
 CONSTRAINT fk_allocation_voucher FOREIGN KEY (voucher_id) REFERENCES vouchers(id),
 CONSTRAINT ck_allocation CHECK (min_order>=0 AND discount_amount>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE voucher_adjustments (
 id BINARY(16) NOT NULL PRIMARY KEY,
 checkout_group_id BINARY(16) NOT NULL,
 order_id BINARY(16) NULL,
 voucher_id BINARY(16) NULL,
 adjustment_key VARCHAR(128) NOT NULL,
 type VARCHAR(32) NOT NULL,
 grand_total_before BIGINT NOT NULL,
 grand_total_after BIGINT NOT NULL,
 absorbed_amount BIGINT NOT NULL DEFAULT 0,
 idempotency_key VARCHAR(128) NOT NULL,
 created_at DATETIME(6) NOT NULL,
 UNIQUE KEY uq_adjustment_key (adjustment_key),
 KEY ix_adjustment_group (checkout_group_id,created_at),
 CONSTRAINT fk_adjustment_group FOREIGN KEY (checkout_group_id) REFERENCES checkout_groups(id),
 CONSTRAINT ck_adjustment_money CHECK (grand_total_before>=0 AND grand_total_after>=0 AND absorbed_amount>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE checkout_saga_steps (
 checkout_group_id BINARY(16) NOT NULL,
 step_key VARCHAR(128) NOT NULL,
 idempotency_key VARCHAR(128) NOT NULL,
 state VARCHAR(16) NOT NULL,
 payload JSON NOT NULL,
 result JSON NULL,
 attempt_count INT NOT NULL DEFAULT 0,
 next_attempt_at DATETIME(6) NULL,
 lease_until DATETIME(6) NULL,
 updated_at DATETIME(6) NOT NULL,
 PRIMARY KEY (checkout_group_id,step_key),
 KEY ix_saga_due (state,next_attempt_at,lease_until),
 CONSTRAINT fk_saga_group FOREIGN KEY (checkout_group_id) REFERENCES checkout_groups(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE outbox_events (
 event_id BINARY(16) NOT NULL PRIMARY KEY,
 aggregate_type VARCHAR(32) NOT NULL,
 aggregate_id BINARY(16) NOT NULL,
 event_type VARCHAR(64) NOT NULL,
 schema_version INT NOT NULL,
 payload JSON NOT NULL,
 occurred_at DATETIME(6) NOT NULL,
 published_at DATETIME(6) NULL,
 attempt_count INT NOT NULL DEFAULT 0,
 last_error VARCHAR(1024) NULL,
 dlq_at DATETIME(6) NULL,
 KEY ix_outbox_pending (published_at,occurred_at),
 KEY ix_outbox_aggregate (aggregate_type,aggregate_id,occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE idempotency_keys (
 `key` VARCHAR(128) NOT NULL,
 user_id BINARY(16) NOT NULL,
 operation VARCHAR(32) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 response_snapshot JSON NULL,
 status VARCHAR(16) NOT NULL,
 expires_at DATETIME(6) NOT NULL,
 PRIMARY KEY (`key`,user_id,operation),
 KEY ix_idempotency_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
