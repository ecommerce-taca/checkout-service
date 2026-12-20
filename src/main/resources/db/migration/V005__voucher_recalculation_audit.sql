CREATE TABLE voucher_recalculation_audit (
 id BINARY(16) NOT NULL PRIMARY KEY,
 checkout_group_id BINARY(16) NOT NULL,
 idempotency_key VARCHAR(128) NOT NULL,
 request_snapshot JSON NOT NULL,
 created_at DATETIME(6) NOT NULL,
 UNIQUE KEY uq_recalc_audit (checkout_group_id,idempotency_key),
 CONSTRAINT fk_recalc_audit_group FOREIGN KEY (checkout_group_id) REFERENCES checkout_groups(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
