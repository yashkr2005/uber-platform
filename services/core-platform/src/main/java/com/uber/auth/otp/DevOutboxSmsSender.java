package com.uber.auth.otp;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Local development only: instead of sending, keeps the latest text for each
 * number in Redis ({@code dev:sms:<number>}) for as long as a code is valid.
 * Read it with {@code make sms-code PHONE=+91...}; tests read it directly.
 *
 * <p>Never logs the text: a code in a log file is a code anyone with log access
 * can use. SmsConfig only creates this sender when
 * {@code uber.auth.dev-integrations-allowed} is true.
 */
public class DevOutboxSmsSender implements SmsSender {

    static final String KEY_PREFIX = "dev:sms:";

    private final StringRedisTemplate redis;
    private final Duration keep;

    public DevOutboxSmsSender(StringRedisTemplate redis, Duration keep) {
        this.redis = redis;
        this.keep = keep;
    }

    @Override
    public void send(String e164Phone, String text) {
        redis.opsForValue().set(KEY_PREFIX + e164Phone, text, keep);
    }
}
