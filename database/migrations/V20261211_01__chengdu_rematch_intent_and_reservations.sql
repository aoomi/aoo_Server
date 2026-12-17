-- Storage for the opt-in Chengdu follow-up flow. The migration alone never enables a route.
CREATE TABLE aoo_hall_chengdu_rematch_origin (
  source_room_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  scope_type VARCHAR(16) NOT NULL,
  club_id BIGINT UNSIGNED NULL,
  union_id BIGINT UNSIGNED NULL,
  template_code VARCHAR(64) NULL,
  CONSTRAINT fk_chengdu_rematch_origin_room FOREIGN KEY(source_room_id) REFERENCES aoo_hall_room(room_id),
  CONSTRAINT ck_chengdu_rematch_origin_scope CHECK (
    (scope_type='PERSONAL' AND club_id IS NULL AND union_id IS NULL AND template_code IS NULL)
    OR (scope_type='CLUB' AND club_id IS NOT NULL AND union_id IS NOT NULL AND template_code IS NOT NULL))
) ENGINE=InnoDB;

CREATE TABLE aoo_hall_chengdu_rematch_viewer (
  source_room_id BIGINT UNSIGNED NOT NULL,
  account_id BIGINT UNSIGNED NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  lifecycle_epoch BIGINT UNSIGNED NOT NULL,
  expires_at TIMESTAMP(3) NOT NULL,
  PRIMARY KEY (source_room_id,account_id),
  CONSTRAINT fk_chengdu_rematch_viewer_room FOREIGN KEY (source_room_id) REFERENCES aoo_hall_room(room_id)
) ENGINE=InnoDB;

CREATE TABLE aoo_hall_chengdu_rematch_intent (
  source_room_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  creator_account_id BIGINT UNSIGNED NOT NULL,
  creator_session_id VARCHAR(128) NOT NULL,
  operation_key VARCHAR(128) NOT NULL UNIQUE,
  target_room_id BIGINT UNSIGNED NULL UNIQUE,
  expires_at TIMESTAMP(3) NULL,
  CONSTRAINT fk_chengdu_rematch_source_room FOREIGN KEY(source_room_id) REFERENCES aoo_hall_room(room_id),
  CONSTRAINT fk_chengdu_rematch_target_room FOREIGN KEY(target_room_id) REFERENCES aoo_hall_room(room_id),
  CONSTRAINT ck_chengdu_rematch_target_state CHECK ((target_room_id IS NULL AND expires_at IS NULL)
    OR (target_room_id IS NOT NULL AND target_room_id<>source_room_id))
) ENGINE=InnoDB;

CREATE TABLE aoo_hall_chengdu_rematch_reservation (
  source_room_id BIGINT UNSIGNED NOT NULL,
  account_id BIGINT UNSIGNED NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  status VARCHAR(16) NOT NULL,
  PRIMARY KEY (source_room_id,account_id),
  KEY ix_chengdu_rematch_reservation_status (status,source_room_id),
  CONSTRAINT fk_chengdu_rematch_reservation FOREIGN KEY(source_room_id) REFERENCES aoo_hall_chengdu_rematch_intent(source_room_id),
  CONSTRAINT ck_chengdu_rematch_reservation_status CHECK(status IN('RESERVED','JOINING','JOINED','EXPIRED','EXITED'))
) ENGINE=InnoDB;
