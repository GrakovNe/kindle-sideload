-- The conversion queue is polled every 100ms by status and creation time; without an index every
-- poll was a full scan of a table that only grows, so the pickup latency degraded over time.
CREATE INDEX idx_convertation_task_status_created_at ON convertation_task (status, created_at);