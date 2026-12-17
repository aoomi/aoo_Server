-- Keep Club desk occupants independently of the ended game's admission and game tickets.
CREATE TABLE aoo_hall_club_terminal_seat (
  source_room_id BIGINT UNSIGNED NOT NULL,
  account_id BIGINT UNSIGNED NOT NULL,
  display_room_id BIGINT UNSIGNED NOT NULL,
  seat_no SMALLINT UNSIGNED NOT NULL,
  released_at DATETIME(3) NULL,
  release_kind VARCHAR(12) NULL,
  PRIMARY KEY (source_room_id,account_id),
  KEY ix_club_terminal_seat_display (display_room_id,released_at),
  KEY ix_club_terminal_seat_account (account_id,released_at),
  CONSTRAINT fk_club_terminal_seat_source FOREIGN KEY (source_room_id) REFERENCES aoo_hall_room(room_id),
  CONSTRAINT fk_club_terminal_seat_display FOREIGN KEY (display_room_id) REFERENCES aoo_hall_room(room_id)
) ENGINE=InnoDB;
