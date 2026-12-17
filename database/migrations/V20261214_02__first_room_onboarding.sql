-- Install inert. Activate once, after all Hall and room-authority writers run
-- the same feature code. Never backfill, move the cutoff, or reset it on restart.
CREATE TABLE aoo_room_onboarding_rollout (
  feature_key VARCHAR(32) NOT NULL PRIMARY KEY,
  activated_at TIMESTAMP(3) NULL
);
INSERT INTO aoo_room_onboarding_rollout(feature_key, activated_at) VALUES ('first_room', NULL);

CREATE TABLE aoo_room_onboarding_first (
  account_id BIGINT NOT NULL PRIMARY KEY,
  room_id BIGINT NOT NULL,
  room_instance_id VARCHAR(128) NOT NULL,
  lifecycle_epoch BIGINT NOT NULL,
  seated_at TIMESTAMP(3) NOT NULL,
  ended_at TIMESTAMP(3) NULL,
  CONSTRAINT fk_room_onboarding_account FOREIGN KEY (account_id) REFERENCES aoo_account(account_id) ON DELETE CASCADE
);

CREATE TABLE aoo_room_onboarding_hint (
  account_id BIGINT NOT NULL,
  hint_key VARCHAR(32) NOT NULL,
  token_hash CHAR(64) NOT NULL,
  leased_until TIMESTAMP(3) NOT NULL,
  acknowledged_at TIMESTAMP(3) NULL,
  PRIMARY KEY (account_id, hint_key),
  CONSTRAINT chk_room_onboarding_hint CHECK (hint_key IN ('open_room_rules', 'room_dissolve')),
  CONSTRAINT fk_room_onboarding_first FOREIGN KEY (account_id) REFERENCES aoo_room_onboarding_first(account_id) ON DELETE CASCADE
);
