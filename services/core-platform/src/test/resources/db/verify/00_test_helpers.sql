-- =============================================================================
-- Shared assertion helpers for the schema guardrail tests.
--
-- scripts/db/verify-migrations.sh runs, inside ONE transaction that is rolled
-- back at the end:  all migrations -> this file -> 01_..., 02_..., ... in order.
-- Functions live in pg_temp, so they vanish with the session.
-- =============================================================================

-- Asserts that p_sql is rejected, by constraint name or by a message fragment.
-- The statement runs in a sub-transaction, so a rejected statement leaves no trace.
CREATE FUNCTION pg_temp.expect_error(p_label text, p_sql text, p_expected text)
    RETURNS void
    LANGUAGE plpgsql
AS
$$
DECLARE
    v_constraint text;
    v_message    text;
BEGIN
    BEGIN
        EXECUTE p_sql;
    EXCEPTION
        WHEN OTHERS THEN
            GET STACKED DIAGNOSTICS v_constraint = CONSTRAINT_NAME, v_message = MESSAGE_TEXT;
            IF v_constraint = p_expected OR position(p_expected IN v_message) > 0 THEN
                RAISE NOTICE 'PASS  % (rejected: %)', p_label, p_expected;
                RETURN;
            END IF;
            RAISE EXCEPTION 'FAIL  %: expected "%", got constraint=% message=%',
                p_label, p_expected, v_constraint, v_message;
    END;
    RAISE EXCEPTION 'FAIL  %: statement succeeded but should have been rejected by "%"', p_label, p_expected;
END;
$$;

CREATE FUNCTION pg_temp.expect_true(p_label text, p_condition boolean)
    RETURNS void
    LANGUAGE plpgsql
AS
$$
BEGIN
    IF p_condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', p_label;
    END IF;
    RAISE NOTICE 'PASS  %', p_label;
END;
$$;
