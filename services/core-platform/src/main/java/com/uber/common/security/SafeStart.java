package com.uber.common.security;

import com.uber.auth.AuthProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Does not start with a setting that quietly takes a protection away. A variable somebody
 * has set "only for a moment" looks like any other, everything works, and nobody notices.
 * Here it is noticed before the first request.
 *
 * <p>Stand-ins that pass every check (test CAPTCHA, a chat instead of SMS, a payment
 * provider that moves no money) refuse to start by themselves: see dev-integrations-allowed.
 */
@Component
@DependsOnDatabaseInitialization
class SafeStart {

    /** What the app's login could do in the database besides its work. */
    record Login(boolean encrypted, boolean almighty, boolean mayCreateTables, boolean mayEditTheBooks) {
    }

    SafeStart(Environment settings, AuthProperties auth, JdbcClient jdbc) {
        Login login = jdbc.sql("""
                SELECT (SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()) AS encrypted,
                       rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls AS almighty,
                       has_schema_privilege(current_schema(), 'CREATE') AS may_create_tables,
                       has_table_privilege('ledger_entries', 'UPDATE, DELETE, TRUNCATE') AS may_edit_the_books
                FROM pg_roles WHERE rolname = current_user""").query(Login.class).single();
        List<String> problems = problems(settings, auth.devIntegrationsAllowed(), login);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Not started, because it would not be safe: " + String.join("; ", problems));
        }
    }

    static List<String> problems(Environment settings, boolean inDevelopment, Login login) {
        List<String> problems = new ArrayList<>();
        if (!inDevelopment && (!settings.getProperty("server.ssl.enabled", Boolean.class, true) || !"internal".equals(settings.getProperty("server.ssl.bundle"))
                || !"need".equalsIgnoreCase(settings.getProperty("server.ssl.client-auth")))) {
            problems.add("server.ssl: anybody in the network could call the API without going through Envoy");
        }
        if (settings.getProperty("server.port", "8080").equals(settings.getProperty("management.server.port")) && !settings.getProperty("server.port", "").equals("0")) {
            problems.add("management.server.port is the public port: health and metrics would be open to everybody");
        }
        if (!"internal".equals(settings.getProperty("spring.data.redis.ssl.bundle")) || settings.getProperty("spring.data.redis.username", "").isBlank()) {
            problems.add("spring.data.redis: needs ssl.bundle and a username, or codes and sessions cross the network readable for everybody");
        }
        String jdbc = "spring.datasource.hikari.data-source-properties.sslmode";
        if (!"verify-full".equals(settings.getProperty(jdbc)) || settings.getProperty("spring.datasource.url", "").contains("ssl")
                || settings.getProperty("uber.replica.url", "").contains("ssl")) {
            problems.add(jdbc + " must be verify-full, and no database URL may say something else about ssl");
        }
        if (!login.encrypted()) {
            problems.add("PgBouncer speaks to Postgres without encryption (server_tls_sslmode)");
        }
        if (login.almighty() || login.mayCreateTables() || login.mayEditTheBooks()) {
            problems.add("the login of spring.datasource may do more than the app needs (V8 has the rights of uber_app)");
        }
        return problems;
    }
}
