CREATE TABLE aoo_round_started (
    room_instance_id VARCHAR(128) NOT NULL,
    series_ordinal BIGINT NOT NULL CHECK (series_ordinal >= 0),
    round_no INT NOT NULL CHECK (round_no > 0),
    room_id BIGINT NOT NULL CHECK (room_id > 0),
    game_id INT NOT NULL CHECK (game_id > 0),
    started_millis BIGINT NOT NULL CHECK (started_millis >= 0),
    people_known BOOLEAN NOT NULL,
    PRIMARY KEY (room_instance_id, series_ordinal, round_no)
);
CREATE INDEX ix_round_started_window ON aoo_round_started(started_millis,game_id);
CREATE TABLE aoo_round_start_player (
    room_instance_id VARCHAR(128) NOT NULL,
    series_ordinal BIGINT NOT NULL,
    round_no INT NOT NULL,
    player_id BIGINT NOT NULL CHECK (player_id > 0),
    PRIMARY KEY (room_instance_id,series_ordinal,round_no,player_id),
    FOREIGN KEY (room_instance_id,series_ordinal,round_no) REFERENCES aoo_round_started(room_instance_id,series_ordinal,round_no)
);
