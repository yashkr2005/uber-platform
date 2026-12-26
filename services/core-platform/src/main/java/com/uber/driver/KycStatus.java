package com.uber.driver;

/** "Know your customer": how far the check of a driver's papers is. Only APPROVED drivers may go online. */
public enum KycStatus {
    PENDING, UNDER_REVIEW, APPROVED, REJECTED, SUSPENDED
}
