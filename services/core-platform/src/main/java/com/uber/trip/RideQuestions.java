package com.uber.trip;

import java.util.Optional;
import java.util.UUID;

/** Whether the rider is being asked if everything is all right. The safety check implements it, so that trips do not have to know it. */
public interface RideQuestions {

    /** @return what the question is about (LONG_STOP, ROUTE_DEVIATION ...), the same words as in the push "ride_check" */
    Optional<String> openFor(UUID tripId);
}
