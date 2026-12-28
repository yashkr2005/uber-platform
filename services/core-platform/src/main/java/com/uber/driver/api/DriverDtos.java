package com.uber.driver.api;

import com.uber.auth.api.AuthDtos;
import com.uber.driver.Driver;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Request and response bodies for drivers. As in AuthDtos, a request can only
 * fill the fields listed here: {"kycStatus":"APPROVED"} or {"ratingAvg":5}
 * changes nothing (mass assignment, OWASP API3).
 */
public final class DriverDtos {

    private static final String TIER = "AUTO|MINI|SEDAN|XL|PREMIER";
    private static final String TIER_MESSAGE = "must be AUTO, MINI, SEDAN, XL or PREMIER";
    /* Spaces, dots, dashes and slashes are removed; 4 to 15 letters and digits must be left. */
    private static final String PLATE = "[\\s./-]*([A-Za-z0-9][\\s./-]*){4,15}";
    private static final String PLATE_MESSAGE = "must be a number plate such as KA 01 AB 1234";
    private static final String LICENSE = "[\\s./-]*([A-Za-z0-9][\\s./-]*){5,20}";
    private static final String LICENSE_MESSAGE = "must be a licence number such as KA01 20110012345";
    private static final String TEXT = "[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+";
    private static final String TEXT_MESSAGE = "must not contain control characters or invisible ones";

    private DriverDtos() {
    }

    /** Sign-up: the account as for riders (AuthDtos.RegisterRequest), plus vehicle and licence. */
    public record DriverRegisterRequest(
            @NotBlank @Size(max = 32) String phone,
            @NotBlank @Size(max = 120) @Pattern(regexp = AuthDtos.NAME, message = AuthDtos.NAME_MESSAGE) String fullName,
            @NotBlank @Size(min = 8, max = 128) String password,
            @NotBlank @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{1,31}", message = "must be a city code such as BLR") String cityId,
            @NotBlank @Size(max = 128) String verificationToken,
            @Size(max = 320) String email,
            @Size(max = 128) String emailVerificationToken,
            @NotNull @Pattern(regexp = TIER, message = TIER_MESSAGE) String vehicleTier,
            @NotBlank @Size(max = 32) @Pattern(regexp = PLATE, message = PLATE_MESSAGE) String vehiclePlate,
            @NotBlank @Size(max = 80) @Pattern(regexp = TEXT, message = TEXT_MESSAGE) String vehicleModel,
            @NotBlank @Size(max = 32) @Pattern(regexp = LICENSE, message = LICENSE_MESSAGE) String licenseNumber) {
    }

    /** A corrected application: vehicle and licence, all four again. */
    public record ApplicationRequest(
            @NotNull @Pattern(regexp = TIER, message = TIER_MESSAGE) String vehicleTier,
            @NotBlank @Size(max = 32) @Pattern(regexp = PLATE, message = PLATE_MESSAGE) String vehiclePlate,
            @NotBlank @Size(max = 80) @Pattern(regexp = TEXT, message = TEXT_MESSAGE) String vehicleModel,
            @NotBlank @Size(max = 32) @Pattern(regexp = LICENSE, message = LICENSE_MESSAGE) String licenseNumber) {
    }

    public record AvailabilityRequest(@NotNull Boolean online) {
    }

    /** What drivers see of themselves. */
    public record DriverProfile(
            UUID driverId,
            String fullName,
            String cityId,
            String kycStatus,
            String kycReason,
            boolean online,
            boolean onTrip,
            String vehicleTier,
            String vehiclePlate,
            String vehicleModel,
            BigDecimal rating,
            int totalTrips) {

        static DriverProfile of(Driver d) {
            return new DriverProfile(d.driverId(), d.fullName(), d.cityId(), d.kycStatus().name(), d.kycReason(), d.online(), d.onTrip(),
                    d.vehicleTier(), d.vehiclePlate(), d.vehicleModel(), d.ratingAvg(), d.totalTrips());
        }
    }
}
