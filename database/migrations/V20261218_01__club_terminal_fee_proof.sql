-- Forward only. Existing rooms retain NULL proof and due time.
ALTER TABLE aoo_hall_room_entry_policy
    ADD COLUMN terminal_fee_proof JSON DEFAULT NULL,
    ADD COLUMN terminal_fee_due_at DATETIME(3) DEFAULT NULL,
    ALGORITHM=INSTANT;
ALTER TABLE aoo_hall_room_entry_policy
    ADD INDEX idx_aoo_entry_policy_terminal_fee_due (terminal_fee_due_at,room_id),
    ALGORITHM=INPLACE, LOCK=NONE;
