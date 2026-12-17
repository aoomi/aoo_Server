-- Newly created alliance rooms only; never backfill the mode of historical rooms.
CREATE TABLE IF NOT EXISTS aoo_hall_room_entry_policy (
    room_id BIGINT NOT NULL PRIMARY KEY,
    club_id BIGINT NOT NULL,
    union_id BIGINT NOT NULL,
    minimum_score VARCHAR(85) NOT NULL
);
