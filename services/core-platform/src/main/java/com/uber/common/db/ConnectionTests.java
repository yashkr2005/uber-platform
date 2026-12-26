package com.uber.common.db;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Tests every database connection before it is used.
 *
 * <p>By default the pool trusts one that has worked in the last half second, and with
 * jobs that ask several times a second there always is one. When Postgres freezes,
 * requests would then hang for ten seconds, and Envoy would give up on them, instead
 * of getting a 503 in time. The test costs one tiny round trip per transaction.
 *
 * <p>Minus one, because a new connection is handed over in the same millisecond, and
 * PgBouncer opens it without asking Postgres. The pool takes this from a system
 * property only, and reads it once: a BeanFactoryPostProcessor runs before all beans.
 */
@Configuration(proxyBeanMethods = false)
class ConnectionTests {

    @Bean
    static BeanFactoryPostProcessor testEveryConnection() {
        System.setProperty("com.zaxxer.hikari.aliveBypassWindowMs", "-1");
        return beans -> { };
    }
}
