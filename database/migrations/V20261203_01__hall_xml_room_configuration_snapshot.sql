-- Business snapshot: XML is the source of configuration; a room retains its admitted configuration.
CREATE TABLE IF NOT EXISTS aoo_hall_room_configuration_snapshot (
    room_id BIGINT NOT NULL PRIMARY KEY,
    configuration_payload LONGTEXT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
);
