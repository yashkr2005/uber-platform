package com.uber.trip;

/** Who changes a trip, as in the column trips.cancelled_by. SYSTEM is us: no driver found, or ended by support. */
public enum Party { RIDER, DRIVER, SYSTEM }
