package com.uber.driver;

import com.uber.auth.crypto.PhoneNumbers;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What a driver applies with: the vehicle and the licence, in one canonical
 * form each, so "ka-01 ab 1234" and "KA01AB1234" are the same car.
 *
 * <p>The licence number itself is never stored, only its keyed hash. That is
 * enough to find out that one licence is used twice, and to compare it with the
 * number an admin reads from the document.
 */
public record Application(String tier, String plate, String model, String licenseHash) {

    private static final Pattern SEPARATORS = Pattern.compile("[\\s./-]");

    public static Application of(String tier, String plate, String model, String licenseNumber, PhoneNumbers hasher) {
        return new Application(tier, compact(plate), model.strip(), licenseHash(licenseNumber, hasher));
    }

    /** "license:" keeps it apart from the hashes of phone numbers, which use the same key. */
    public static String licenseHash(String licenseNumber, PhoneNumbers hasher) {
        return hasher.hash("license:" + compact(licenseNumber));
    }

    private static String compact(String input) {
        return SEPARATORS.matcher(input).replaceAll("").toUpperCase(Locale.ROOT);
    }
}
