-- =============================================================================
-- Sends the events since a certain moment to Kafka again, for a Kafka that has lost
-- its disk (scripts/ops/events-resend.sh; the moment is in the setting events.since).
--
-- Every event stays in this table for 7 days after it was sent. Here it only becomes a
-- waiting one again; the relay in core-platform does the rest, in the right order for
-- each ride, new events after the old ones. Nothing happens twice because of it: every
-- reader ignores what it has already seen, so nobody pays a second time.
-- =============================================================================
UPDATE outbox_events
SET status = 'PENDING', published_at = NULL, next_attempt_at = now()
WHERE status = 'PUBLISHED' AND created_at >= current_setting('events.since')::timestamptz;
