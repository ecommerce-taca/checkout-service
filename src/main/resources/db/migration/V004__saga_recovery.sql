ALTER TABLE checkout_groups ADD COLUMN recovery_owner VARCHAR(64) NULL,
 ADD COLUMN recovery_until DATETIME(6) NULL,
 ADD COLUMN recovery_attempts INT NOT NULL DEFAULT 0,
 ADD COLUMN recovery_dlq BOOLEAN NOT NULL DEFAULT FALSE,
 ADD KEY ix_checkout_recovery_lease (recovery_dlq,recovery_until,status);
-- Earlier versions did not persist the full recovery context.
UPDATE checkout_groups SET recovery_dlq=TRUE WHERE status IN ('PENDING','RECONCILING');
ALTER TABLE outbox_events ADD COLUMN next_attempt_at DATETIME(6) NULL,
 ADD COLUMN lease_owner VARCHAR(64) NULL, ADD COLUMN lease_until DATETIME(6) NULL,
 ADD KEY ix_outbox_delivery (event_type,published_at,dlq_at,next_attempt_at);
