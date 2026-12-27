-- =============================================================================
-- V7: safety and tracing.
--
--   1. safety_cases   : a ride somebody has to look at, from the first doubt to
--                       the decision of a person.
--   2. trace_parent   : so that everything that happens for one trip, also hours
--                       later and on other pods, shows up in one trace.
--
-- Only adds: the version before this one keeps running next to it.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. safety_cases
--
-- ASKED    the rider's phone shows "Is everything all right?", until answer_by
-- WAITING  somebody of ours has to look at it
-- CLOSED   the rider has said that all is well, or a person has decided
--
-- Never decides anything about anybody by itself: no block, no lost earnings.
-- -----------------------------------------------------------------------------
CREATE TABLE safety_cases
(
    case_id    uuid        NOT NULL,
    kind       varchar(20) NOT NULL,
    urgent     boolean     NOT NULL,                -- somebody may be in danger
    -- No foreign key: it would forbid to drop the months of trips that are archived (V2).
    trip_id    uuid        NOT NULL,
    rider_id   uuid        NOT NULL,
    driver_id  uuid        NOT NULL,

    status     varchar(8)  NOT NULL,
    answer_by  timestamptz,
    lat        double precision,                    -- where it was; forgotten 90 days after the case was closed
    lng        double precision,
    details    jsonb       NOT NULL DEFAULT '{}'::jsonb,

    created_at timestamptz NOT NULL DEFAULT now(),
    closed_at  timestamptz,
    closed_by  uuid,                                -- the admin; NULL: the rider said that all is well
    outcome    varchar(16),

    CONSTRAINT pk_safety_cases PRIMARY KEY (case_id),
    CONSTRAINT fk_safety_cases_rider FOREIGN KEY (rider_id) REFERENCES users (id),
    CONSTRAINT fk_safety_cases_driver FOREIGN KEY (driver_id) REFERENCES drivers (driver_id),
    CONSTRAINT fk_safety_cases_admin FOREIGN KEY (closed_by) REFERENCES users (id),
    CONSTRAINT chk_safety_cases_kind CHECK (kind IN ('HELP', 'POSSIBLE_CRASH', 'ROUTE_LEFT', 'LONG_STOP', 'NO_SIGNAL',
                                                     'SAME_PAIR', 'NO_MOVEMENT', 'ENDED_ELSEWHERE', 'TOO_FAST')),
    CONSTRAINT chk_safety_cases_status CHECK (status IN ('ASKED', 'WAITING', 'CLOSED')),
    CONSTRAINT chk_safety_cases_asked CHECK (status <> 'ASKED' OR answer_by IS NOT NULL),
    CONSTRAINT chk_safety_cases_outcome CHECK (outcome IN ('RIDER_OK', 'FALSE_ALARM', 'HELPED', 'CONFIRMED')),
    CONSTRAINT chk_safety_cases_closed CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)
        AND (status = 'CLOSED') = (outcome IS NOT NULL) AND (closed_by IS NULL OR status = 'CLOSED')),
    CONSTRAINT chk_safety_cases_place CHECK ((lat IS NULL) = (lng IS NULL)
        AND lat BETWEEN -90 AND 90 AND lng BETWEEN -180 AND 180)
);

-- One open question of a kind per trip, however often and on however many pods it is noticed.
CREATE UNIQUE INDEX uq_safety_cases_open
    ON safety_cases (trip_id, kind)
    WHERE status <> 'CLOSED';

-- The list for the people who look, the urgent and the oldest first.
CREATE INDEX idx_safety_cases_waiting
    ON safety_cases (urgent DESC, case_id)
    WHERE status = 'WAITING';

CREATE INDEX idx_safety_cases_asked
    ON safety_cases (answer_by)
    WHERE status = 'ASKED';

-- "Has this trip had such a case a moment ago?" and "is this pair known already?"
CREATE INDEX idx_safety_cases_trip ON safety_cases (trip_id, kind);
CREATE INDEX idx_safety_cases_rider ON safety_cases (rider_id, case_id DESC);
CREATE INDEX idx_safety_cases_driver ON safety_cases (driver_id, case_id DESC);

-- Places that are to be forgotten.
CREATE INDEX idx_safety_cases_places
    ON safety_cases (closed_at)
    WHERE lat IS NOT NULL AND status = 'CLOSED';

COMMENT ON TABLE safety_cases IS 'Rides somebody has to look at: possible danger, and signs of fraud. People decide, never the program.';


-- -----------------------------------------------------------------------------
-- 2. trace_parent
--
-- The W3C traceparent of the booking ("00-<trace>-<span>-<flags>", 55 characters).
-- A search for a driver, or a payment, goes on for minutes on any pod; with this
-- its steps belong to the trace of the tap that has caused them. NULL: not traced.
-- -----------------------------------------------------------------------------
ALTER TABLE active_trips
    ADD COLUMN trace_parent varchar(55);

ALTER TABLE payment_orders
    ADD COLUMN trace_parent varchar(55);
