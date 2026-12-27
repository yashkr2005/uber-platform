-- =============================================================================
-- V7 guardrail tests: one open case of a kind per trip, a closed case says how and
-- when it ended, a question has a time limit, places are whole and on earth.
-- Uses users ...001 and ...002 of 01_v1_users_drivers_test.sql, and pg_temp.plan_of of 02.
-- =============================================================================

\warn ''
\warn '== V7: safety ==============================================================='

INSERT INTO safety_cases (case_id, kind, urgent, trip_id, rider_id, driver_id, status, answer_by, lat, lng)
VALUES ('01940000-0000-7000-8000-000000000701', 'LONG_STOP', true, '01940000-0000-7000-8000-0000000007a1',
        '01940000-0000-7000-8000-000000000002', '01940000-0000-7000-8000-000000000001', 'ASKED', now(), 12.97, 77.59);

SELECT pg_temp.expect_error('safety_cases: a second open case of the same kind for the same trip',
    $q$INSERT INTO safety_cases (case_id, kind, urgent, trip_id, rider_id, driver_id, status)
       VALUES ('01940000-0000-7000-8000-000000000702', 'LONG_STOP', true, '01940000-0000-7000-8000-0000000007a1',
               '01940000-0000-7000-8000-000000000002', '01940000-0000-7000-8000-000000000001', 'WAITING')$q$,
    'uq_safety_cases_open');

SELECT pg_temp.expect_error('safety_cases: a question without a time limit would be open for ever',
    $q$UPDATE safety_cases SET answer_by = NULL WHERE case_id = '01940000-0000-7000-8000-000000000701'$q$,
    'chk_safety_cases_asked');

SELECT pg_temp.expect_error('safety_cases: closed, but nobody knows how it ended',
    $q$UPDATE safety_cases SET status = 'CLOSED', closed_at = now() WHERE case_id = '01940000-0000-7000-8000-000000000701'$q$,
    'chk_safety_cases_closed');

SELECT pg_temp.expect_error('safety_cases: an outcome while it is still open',
    $q$UPDATE safety_cases SET outcome = 'HELPED' WHERE case_id = '01940000-0000-7000-8000-000000000701'$q$,
    'chk_safety_cases_closed');

SELECT pg_temp.expect_error('safety_cases: an unknown kind',
    $q$UPDATE safety_cases SET kind = 'BORED' WHERE case_id = '01940000-0000-7000-8000-000000000701'$q$,
    'chk_safety_cases_kind');

SELECT pg_temp.expect_error('safety_cases: half a place',
    $q$UPDATE safety_cases SET lng = NULL WHERE case_id = '01940000-0000-7000-8000-000000000701'$q$,
    'chk_safety_cases_place');

SELECT pg_temp.expect_error('safety_cases: a place that is not on earth',
    $q$UPDATE safety_cases SET lat = 91 WHERE case_id = '01940000-0000-7000-8000-000000000701'$q$,
    'chk_safety_cases_place');

UPDATE safety_cases SET status = 'CLOSED', closed_at = now(), outcome = 'RIDER_OK' WHERE case_id = '01940000-0000-7000-8000-000000000701';

INSERT INTO safety_cases (case_id, kind, urgent, trip_id, rider_id, driver_id, status)
VALUES ('01940000-0000-7000-8000-000000000703', 'LONG_STOP', true, '01940000-0000-7000-8000-0000000007a1',
        '01940000-0000-7000-8000-000000000002', '01940000-0000-7000-8000-000000000001', 'WAITING');
SELECT pg_temp.expect_true('safety_cases: a new case after the first one was closed',
    (SELECT count(*) = 2 FROM safety_cases WHERE trip_id = '01940000-0000-7000-8000-0000000007a1'));

SELECT pg_temp.expect_true('safety_cases: the list of what is waiting uses its small index',
    pg_temp.plan_of($q$SELECT case_id FROM safety_cases WHERE status = 'WAITING' ORDER BY urgent DESC, case_id LIMIT 50$q$)
        LIKE '%idx_safety_cases_waiting%');

SELECT pg_temp.expect_true('safety_cases: whose time to answer is over uses its small index',
    pg_temp.plan_of($q$SELECT case_id FROM safety_cases WHERE status = 'ASKED' AND answer_by <= now() ORDER BY answer_by LIMIT 100$q$)
        LIKE '%idx_safety_cases_asked%');

SELECT pg_temp.expect_true('safety_cases: "has this trip an open question?" uses an index',
    pg_temp.plan_of($q$SELECT kind FROM safety_cases WHERE trip_id = '01940000-0000-7000-8000-0000000007a1' AND status = 'ASKED' ORDER BY case_id DESC LIMIT 1$q$)
        LIKE '%Index%safety_cases%');

SELECT pg_temp.expect_error('safety_cases: a rider with cases cannot be deleted from the table',
    $q$DELETE FROM users WHERE id = '01940000-0000-7000-8000-000000000002'$q$, 'fk_');
