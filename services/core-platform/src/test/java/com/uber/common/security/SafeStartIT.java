package com.uber.common.security;

import com.uber.auth.AuthProperties;
import com.uber.support.AsAdmin;
import com.uber.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The real logins, asked in the real database. */
class SafeStartIT extends IntegrationTest {

    @Autowired
    Environment settings;
    @Autowired
    AuthProperties auth;
    @Autowired
    JdbcClient app;
    @Autowired
    @AsAdmin
    JdbcTemplate owner;

    @Test
    void theOwnerOfTheTablesIsNoLoginForTheApp() {
        assertThatCode(() -> new SafeStart(settings, auth, app)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new SafeStart(settings, auth, JdbcClient.create(owner))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("may do more than the app needs");
    }
}
