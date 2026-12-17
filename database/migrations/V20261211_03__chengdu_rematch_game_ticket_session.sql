-- Optional rematch tickets bind the exact authenticated HTTP session at issuance.
-- The default-off Gateway retains the existing unbound route for older deployments.
ALTER TABLE aoo_hall_game_ticket ADD COLUMN rematch_account_session_id VARCHAR(128) NULL;
