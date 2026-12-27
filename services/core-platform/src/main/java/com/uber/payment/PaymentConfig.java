package com.uber.payment;

import com.uber.auth.AuthProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chooses the payment provider when the app starts. The simulator says "paid" and moves
 * no money, so in production it stops the start instead of giving rides away.
 */
@Configuration
class PaymentConfig {

    @Bean
    PaymentProvider paymentProvider(PaymentProperties properties, AuthProperties auth, JsonMapper json) {
        PaymentProperties.Provider config = properties.provider();
        if (!config.name().equals("simulator")) {
            throw new IllegalStateException("Unknown payment provider '" + config.name() + "' in uber.payments.provider. A real one has to be added first.");
        }
        if (!auth.devIntegrationsAllowed()) {
            throw new IllegalStateException("The payment provider 'simulator' is for development only (it moves no money). Configure a real one, "
                    + "or set uber.auth.dev-integrations-allowed=true (local development only).");
        }
        return new HttpPaymentProvider(config, json);
    }
}
