package com.uber.auth.otp;

/**
 * Sends one text message. Implementations: DevOutboxSmsSender (local runs and
 * tests). A production provider (Twilio, AWS SNS, MSG91, ...) plugs in here;
 * SmsConfig refuses to start without one outside local development.
 */
public interface SmsSender {

    /** @param e164Phone the number in E.164 form, e.g. +919876543210 */
    void send(String e164Phone, String text);
}
