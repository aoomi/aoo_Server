CREATE TABLE IF NOT EXISTS aoo_club_report_close_run (
    report_day DATE NOT NULL PRIMARY KEY,
    captured_at TIMESTAMP(3) NOT NULL
);
CREATE TABLE IF NOT EXISTS aoo_club_report_close_balance (
    club_id BIGINT NOT NULL,
    player_id BIGINT NOT NULL,
    report_day DATE NOT NULL,
    points VARCHAR(160) NOT NULL,
    PRIMARY KEY (club_id, player_id, report_day)
);
