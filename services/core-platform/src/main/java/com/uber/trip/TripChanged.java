package com.uber.trip;

import java.util.UUID;

/**
 * Told to the rest of this app (Spring events) right after a change of a trip is
 * saved: for what has to happen now, on this pod. Everybody else reads the topic
 * trip.events.
 *
 * <p>Nothing important may depend on it: the pod can die before. Whatever a
 * listener does is repeated by a job that reads Postgres.
 *
 * @param offerId         the offer that was open or has just been accepted, else null
 * @param offeredDriverId whose offer that was
 */
public record TripChanged(Trip trip, UUID offerId, UUID offeredDriverId) {
}
