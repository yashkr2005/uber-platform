package com.uber.call;

import com.uber.auth.AuthProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Chooses who connects the calls when the app starts. The stand-in connects nobody, so production does not start with it. */
@Configuration
class CallConfig {

    @Bean
    NumberMasking numberMasking(@Value("${uber.calls.provider}") String provider, AuthProperties auth) {
        if (!provider.equals("stand-in")) {
            throw new IllegalStateException("Unknown provider '" + provider + "' in uber.calls.provider. A real one has to be added first.");
        }
        if (!auth.devIntegrationsAllowed()) {
            throw new IllegalStateException("The provider 'stand-in' for calls is for development only (it connects nobody). Configure a real one, "
                    + "or set uber.auth.dev-integrations-allowed=true (local development only).");
        }
        return new StandInNumbers();
    }
}
