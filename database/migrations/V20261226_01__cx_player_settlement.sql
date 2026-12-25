-- One immutable summary per actual participation period, including renewals at the same chair.
CREATE TABLE IF NOT EXISTS aoo_cx_player_settlement (
    room_id BIGINT NOT NULL,
    player_id BIGINT NOT NULL,
    cycle_no BIGINT NOT NULL,
    play_version VARCHAR(64) NOT NULL,
    settlement_mode VARCHAR(32) NOT NULL,
    first_hand INT NOT NULL,
    last_hand INT NOT NULL,
    played_hands INT NOT NULL,
    net_score BIGINT NOT NULL,
    started_at_ms BIGINT NOT NULL,
    ended_at_ms BIGINT NOT NULL,
    result_payload TEXT NOT NULL,
    PRIMARY KEY(room_id,player_id,cycle_no)
);
