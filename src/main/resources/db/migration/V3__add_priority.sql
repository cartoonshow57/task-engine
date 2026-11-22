ALTER TABLE tasks
    ADD COLUMN priority INT NOT NULL DEFAULT 5,
    ADD CONSTRAINT chk_tasks_priority CHECK (priority BETWEEN 0 AND 9);

DROP INDEX idx_tasks_claimable;

CREATE INDEX idx_tasks_claimable ON tasks (priority DESC, run_at) WHERE status = 'PENDING';