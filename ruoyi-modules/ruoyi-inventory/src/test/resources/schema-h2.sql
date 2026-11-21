CREATE TABLE IF NOT EXISTS inventory_task_owner (
    task_id    VARCHAR(64) NOT NULL,
    task_kind  VARCHAR(16) NOT NULL,
    user_id    BIGINT      NOT NULL,
    user_name  VARCHAR(64) NULL,
    created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (task_kind, task_id)
);
