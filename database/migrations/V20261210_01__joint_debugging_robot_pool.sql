-- Development robots have permanent accounts/profiles and reusable, fenced room leases.
CREATE TABLE IF NOT EXISTS aoo_joint_debugging_robot_pool_lock (
    pool_id INT NOT NULL PRIMARY KEY
);
INSERT INTO aoo_joint_debugging_robot_pool_lock(pool_id) VALUES(1)
    ON DUPLICATE KEY UPDATE pool_id=pool_id;

CREATE TABLE IF NOT EXISTS aoo_joint_debugging_robot (
    slot_no INT NOT NULL PRIMARY KEY,
    account_id BIGINT NOT NULL,
    nickname VARCHAR(96) NOT NULL,
    leased_room_id BIGINT NULL,
    room_instance_id VARCHAR(128) NULL,
    leased_at TIMESTAMP(3) NULL,
    created_at TIMESTAMP(3) NOT NULL,
    updated_at TIMESTAMP(3) NOT NULL,
    UNIQUE KEY uk_joint_debugging_robot_account(account_id),
    KEY idx_joint_debugging_robot_room(leased_room_id,room_instance_id),
    CONSTRAINT fk_joint_debugging_robot_account FOREIGN KEY(account_id) REFERENCES aoo_account(account_id)
);
-- Never delete robot accounts/profiles when returning a robot to the pool.
