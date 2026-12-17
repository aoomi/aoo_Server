-- Forward-only, no backfill. NULL = no ownership transfer since the original create.
ALTER TABLE aoo_room_runtime_identity_authority
    ADD COLUMN recovery_commit_proof CHAR(64) NULL;
