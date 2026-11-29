-- Checks that the claim query uses idx_tasks_claimable.
-- WARNING: this empties the tasks table. Stop the app first.
\echo '--- Scenario 1: 20,000 due tasks with mixed priorities'
TRUNCATE tasks RESTART IDENTITY;
INSERT INTO tasks (type, max_attempts, priority)
SELECT 'noop', 3, (random() * 9)::int FROM generate_series(1, 20000);
ANALYZE tasks;
EXPLAIN (ANALYZE, BUFFERS)
SELECT id FROM tasks
WHERE status = 'PENDING' AND run_at <= now()
ORDER BY priority DESC, run_at
LIMIT 1
FOR UPDATE SKIP LOCKED;

\echo '--- Scenario 2: 20,000 urgent tasks not due for an hour, plus 20,000 due tasks'
TRUNCATE tasks RESTART IDENTITY;
INSERT INTO tasks (type, max_attempts, priority, run_at)
SELECT 'later', 3, 9, now() + interval '1 hour' FROM generate_series(1, 20000);
INSERT INTO tasks (type, max_attempts, priority)
SELECT 'noop', 3, 5 FROM generate_series(1, 20000);
ANALYZE tasks;
EXPLAIN (ANALYZE, BUFFERS)
SELECT id FROM tasks
WHERE status = 'PENDING' AND run_at <= now()
ORDER BY priority DESC, run_at
LIMIT 1
FOR UPDATE SKIP LOCKED;

\echo '--- Scenario 3: 100,000 urgent tasks (different times) not due for an hour, plus 20,000 due tasks'
TRUNCATE tasks RESTART IDENTITY;
INSERT INTO tasks (type, max_attempts, priority, run_at)
SELECT 'later', 3, 9, now() + interval '1 hour' + (g * interval '1 millisecond')
FROM generate_series(1, 100000) AS g;
INSERT INTO tasks (type, max_attempts, priority)
SELECT 'noop', 3, 5 FROM generate_series(1, 20000);
ANALYZE tasks;
EXPLAIN (ANALYZE, BUFFERS)
SELECT id FROM tasks
WHERE status = 'PENDING' AND run_at <= now()
ORDER BY priority DESC, run_at
LIMIT 1
FOR UPDATE SKIP LOCKED;

TRUNCATE tasks RESTART IDENTITY;