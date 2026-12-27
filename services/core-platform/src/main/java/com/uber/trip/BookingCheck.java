package com.uber.trip;

import com.uber.common.web.ApiException;

import java.util.UUID;

/**
 * Something else that has a say in whether a rider may book: other parts of the app
 * implement it, so that trips do not have to know them.
 */
public interface BookingCheck {

    /** @throws ApiException if not, with the reason for the app */
    void mayBook(UUID riderId);
}
