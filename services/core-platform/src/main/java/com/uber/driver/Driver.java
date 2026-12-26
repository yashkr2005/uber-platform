package com.uber.driver;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A row of the {@code drivers} table with the name of its account.
 *
 * @param kycReason     why the application was refused or the driver suspended, else null
 * @param currentStatus OFFLINE, AVAILABLE or ON_TRIP
 * @param version       grows with every change; a decision names the version it was made on
 */
public record Driver(
        UUID driverId,
        String fullName,
        String cityId,
        KycStatus kycStatus,
        String kycReason,
        String currentStatus,
        String vehicleTier,
        String vehiclePlate,
        String vehicleModel,
        BigDecimal ratingAvg,
        int totalTrips,
        long version,
        Instant createdAt) {

    static final String COLUMNS = """
            d.driver_id, u.full_name, d.city_id, d.kyc_status, d.kyc_reason, d.current_status, d.vehicle_tier,
            d.vehicle_plate, d.vehicle_model, d.rating_avg, d.total_trips, d.version, d.created_at""";

    public boolean online() {
        return !currentStatus.equals("OFFLINE");
    }

    public boolean onTrip() {
        return currentStatus.equals("ON_TRIP");
    }
}
