CREATE TABLE aoo_club_viewer_origin (
 room_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
 account_id BIGINT UNSIGNED NOT NULL,
 club_id BIGINT UNSIGNED NOT NULL,
 created_at DATETIME(3) NOT NULL,
 CONSTRAINT chk_viewer_origin_positive CHECK (room_id>0 AND account_id>0 AND club_id>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
