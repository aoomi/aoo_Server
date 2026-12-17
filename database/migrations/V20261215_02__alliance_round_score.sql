-- Only rooms registered by the new path opt in; existing rows explicitly stay legacy.
ALTER TABLE aoo_hall_room_entry_policy ADD COLUMN round_points BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE aoo_club_round_score_receipt (
    room_id BIGINT NOT NULL,
    round_no INT NOT NULL,
    room_instance_id VARCHAR(128) NOT NULL,
    club_id BIGINT NOT NULL,
    union_id BIGINT NOT NULL,
    score_scale INT NOT NULL,
    play_version VARCHAR(64) NOT NULL,
    PRIMARY KEY (room_id,round_no)
);
