package com.uber.auth.message;

import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Local development only: instead of sending, keeps the latest text for each number
 * in Redis ({@code dev:sms:<number>}) for five minutes. Read it with {@code make
 * sms-code PHONE=+91...}; tests read it directly.
 */
class DevOutboxSms implements Provider {

    private static final Duration KEEP = Duration.ofMinutes(5);

    private final StringRedisTemplate redis;

    DevOutboxSms(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public String name() {
        return "dev-outbox";
    }

    @Override
    public boolean staysHere() {
        return true;
    }

    @Override
    public void send(String phone, String subject, String text) throws Failed {
        try {
            redis.opsForValue().set("dev:sms:" + phone, text, KEEP);
        } catch (DataAccessException e) {
            throw new Failed(e.getClass().getSimpleName());
        }
    }
}
