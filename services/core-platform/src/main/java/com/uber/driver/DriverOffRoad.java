package com.uber.driver;

import java.util.UUID;

/** A driver takes no rides from now on: gone offline, suspended, or the account is deleted. Published after the change was saved. */
public record DriverOffRoad(UUID driverId) {
}
