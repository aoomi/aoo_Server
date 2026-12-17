-- Preserve complete Club response snapshots for existing idempotent retries.
ALTER TABLE aoo_club_write_idempotency
    MODIFY COLUMN response_json MEDIUMTEXT NOT NULL,
    ALGORITHM=COPY, LOCK=SHARED;
