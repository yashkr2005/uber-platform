-- Only in integration tests; Flyway runs it after the migrations.
--
-- Some statements do not wait until their change is on the disk (Sql.WITHOUT_WAITING_FOR_THE_DISK). That counts for the
-- whole transaction, so one of them inside a booking would make the booking one that a crash can take back, and no
-- test would see it: only the crash does. Here the commit itself fails instead.
CREATE OR REPLACE FUNCTION refuse_without_the_disk() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('synchronous_commit') = 'off' THEN
        RAISE EXCEPTION '% of % does not wait for the disk', TG_OP, TG_TABLE_NAME;
    END IF;
    RETURN NULL;
END $$;

DO $$
DECLARE
    guarded record;
BEGIN
    FOR guarded IN
        SELECT c.relname AS name, CASE c.relname
                   -- What may be written again: who works on it now, when it is looked at next, that it has been sent.
                   WHEN 'active_trips'   THEN 'INSERT OR DELETE OR UPDATE OF driver_id, pin_attempts, pin_version'
                   WHEN 'payment_orders' THEN 'INSERT OR DELETE OR UPDATE OF status, amount'
                   WHEN 'outbox_events'  THEN 'INSERT'
                   WHEN 'tracking_stops' THEN 'INSERT'
                   ELSE 'INSERT OR UPDATE OR DELETE' END AS changes
        FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p') AND NOT c.relispartition
          AND c.relname NOT IN ('leases', 'flyway_schema_history')
    LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS waits_for_the_disk ON %I', guarded.name);
        -- At the end of the transaction, whichever statement came first.
        EXECUTE format('CREATE CONSTRAINT TRIGGER waits_for_the_disk AFTER %s ON %I DEFERRABLE INITIALLY DEFERRED
                        FOR EACH ROW EXECUTE FUNCTION refuse_without_the_disk()', guarded.changes, guarded.name);
    END LOOP;
END $$;
