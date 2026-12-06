-- The conversion queue lives in this table (the ACTIVE status is the queue) and is polled by
-- every application instance. The row itself must record which instance is processing it, so
-- that a second poller can tell an in-flight task from an idle one and skip it through an
-- atomic claim, instead of converting and delivering the same book twice. locked_at older
-- than the worker's stale-lock age belongs to a dead instance and is claimable again.
ALTER TABLE convertation_task ADD COLUMN locked_by VARCHAR;
ALTER TABLE convertation_task ADD COLUMN locked_at TIMESTAMP;