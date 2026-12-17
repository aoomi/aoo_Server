CREATE TABLE IF NOT EXISTS admin_root_owner (
    singleton_id TINYINT NOT NULL PRIMARY KEY,
    operator_id BIGINT UNSIGNED NOT NULL UNIQUE,
    bound_at DATETIME(3) NOT NULL,
    CONSTRAINT chk_admin_root_owner_singleton CHECK(singleton_id=1),
    CONSTRAINT fk_admin_root_owner_account FOREIGN KEY(operator_id) REFERENCES admin_operator_account(operator_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS admin_managed_role (
    role_code VARCHAR(64) PRIMARY KEY,
    created_by BIGINT UNSIGNED NOT NULL,
    CONSTRAINT fk_admin_managed_role FOREIGN KEY(role_code) REFERENCES admin_role(role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- Create no account or privilege by installation; bootstrap requires an interactive operator.
