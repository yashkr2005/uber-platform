package com.uber.common.security;

import com.uber.common.security.SafeStart.Login;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** One wrong variable, and the app does not start. Checked with the settings of production themselves. */
class SafeStartTest {

    private static final Login GOOD = new Login(true, false, false, false);

    private static StandardEnvironment production(Map<String, Object> changed) {
        StandardEnvironment settings = new StandardEnvironment();
        try {
            new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml")).forEach(settings.getPropertySources()::addLast);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        settings.getPropertySources().addFirst(new MapPropertySource("somebody's idea", changed));
        return settings;
    }

    @Test
    void whatWeShipIsSafe() {
        assertThat(SafeStart.problems(production(Map.of()), false, GOOD)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            server.ssl.enabled,                 false,                                          server.ssl
            server.ssl.client-auth,             want,                                           server.ssl
            server.ssl.client-auth,             none,                                           server.ssl
            server.ssl.bundle,                  another,                                        server.ssl
            management.server.port,             8080,                                           management.server.port
            spring.data.redis.ssl.bundle,       '',                                             spring.data.redis
            spring.data.redis.username,         '',                                             spring.data.redis
            spring.datasource.hikari.data-source-properties.sslmode, require,                   sslmode
            spring.datasource.hikari.data-source-properties.sslmode, disable,                   sslmode
            spring.datasource.url,              jdbc:postgresql://db/uber_core?sslmode=disable, sslmode
            uber.replica.url,                   jdbc:postgresql://db/copy?sslmode=prefer,       sslmode
            """)
    void oneWrongSettingStopsTheStart(String setting, String value, String named) {
        assertThat(SafeStart.problems(production(Map.of(setting, value)), false, GOOD)).singleElement().asString().contains(named);
    }

    /** Tests and an IDE call the API without a certificate. Nothing else is easier for them. */
    @Test
    void inDevelopmentOnlyTheCertificatesOfCallersMayBeOff() {
        assertThat(SafeStart.problems(production(Map.of("server.ssl.enabled", "false")), true, GOOD)).isEmpty();
        for (String needed : new String[]{"spring.data.redis.username", "spring.data.redis.ssl.bundle", "spring.datasource.hikari.data-source-properties.sslmode"}) {
            assertThat(SafeStart.problems(production(Map.of(needed, "")), true, GOOD)).as(needed).hasSize(1);
        }
        assertThat(SafeStart.problems(production(Map.of()), true, new Login(true, true, true, true))).hasSize(1);
    }

    @Test
    void aLoginThatMayDoMoreStopsTheStart() {
        for (Login login : new Login[]{new Login(true, true, false, false), new Login(true, false, true, false), new Login(true, false, false, true)}) {
            assertThat(SafeStart.problems(production(Map.of()), false, login)).as(login.toString()).singleElement().asString().contains("uber_app");
        }
        assertThat(SafeStart.problems(production(Map.of()), false, new Login(false, false, false, false))).singleElement().asString().contains("server_tls_sslmode");
    }
}
