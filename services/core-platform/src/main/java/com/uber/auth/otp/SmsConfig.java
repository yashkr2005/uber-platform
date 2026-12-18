package com.uber.auth.otp;

import com.uber.auth.AuthProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Picks the SMS sender from {@code uber.auth.otp.sms-provider}. Fails at startup,
 * not at the first sign-up, when the choice is not allowed or does not exist.
 */
@Configuration
public class SmsConfig {

    @Bean
    SmsSender smsSender(AuthProperties properties, StringRedisTemplate redis) {
        return forProvider(properties, redis);
    }

    public static SmsSender forProvider(AuthProperties properties, StringRedisTemplate redis) {
        String provider = properties.otp().smsProvider();
        if ("dev-outbox".equals(provider)) {
            if (!properties.devIntegrationsAllowed()) {
                throw new IllegalStateException("uber.auth.otp.sms-provider=dev-outbox sends no SMS (it keeps codes in "
                        + "Redis for local development). Configure a real SMS provider, or set "
                        + "uber.auth.dev-integrations-allowed=true (local development only).");
            }
            return new DevOutboxSmsSender(redis, properties.otp().codeTtl());
        }
        throw new IllegalStateException("Unknown uber.auth.otp.sms-provider '" + provider
                + "'. Only dev-outbox exists; a production SMS provider has to be added first.");
    }
}
