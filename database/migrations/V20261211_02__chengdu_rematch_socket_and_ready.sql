-- Authenticated Gateway rooms are the only writers of summary socket proof.
CREATE TABLE aoo_hall_chengdu_summary_socket (
  source_room_id BIGINT UNSIGNED NOT NULL,
  account_id BIGINT UNSIGNED NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  seat_no SMALLINT UNSIGNED NOT NULL,
  lifecycle_epoch BIGINT UNSIGNED NOT NULL,
  connection_id VARCHAR(128) NOT NULL,
  generation BIGINT UNSIGNED NOT NULL,
  expires_at TIMESTAMP(3) NOT NULL,
  PRIMARY KEY (source_room_id,account_id),
  CONSTRAINT fk_chengdu_summary_room FOREIGN KEY (source_room_id) REFERENCES aoo_hall_room(room_id)
) ENGINE=InnoDB;

-- The Hall creates a claim only after authoritative membership in the new room.
-- This is a request-id fence, not a credential; the real room socket still authenticates.
CREATE TABLE aoo_hall_chengdu_rematch_ready (
  target_room_id BIGINT UNSIGNED NOT NULL,
  account_id BIGINT UNSIGNED NOT NULL,
  session_id VARCHAR(128) NOT NULL,
  seat_no SMALLINT UNSIGNED NOT NULL,
  joined_at DATETIME(3) NOT NULL,
  operation_key VARCHAR(128) NOT NULL UNIQUE,
  PRIMARY KEY (target_room_id,account_id),
  CONSTRAINT fk_chengdu_rematch_ready_room FOREIGN KEY (target_room_id) REFERENCES aoo_hall_room(room_id)
) ENGINE=InnoDB;
