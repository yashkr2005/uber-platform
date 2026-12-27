package com.uber.support;

import com.uber.common.db.Migrate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.Arrays;
import java.util.Properties;

/**
 * An empty database next to the one of the app, for tests that would disturb the others:
 * another schema, another key. Made and removed by its owner.
 */
public final class OwnDatabase implements AutoCloseable {

    private final String name;
    private final JdbcClient server;
    private final String url;
    private final String owner;
    private final String password;

    OwnDatabase(String name, JdbcClient server, String serverUrl, String owner, String password) {
        this.name = name;
        this.server = server;
        this.url = serverUrl.replaceFirst("/[^/?]+(\\?|$)", "/" + name + "$1");
        this.owner = owner;
        this.password = password;
        server.sql("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)").update();
        server.sql("CREATE DATABASE " + name).update();
    }

    /** With the program of production, which needs nothing but this. */
    public OwnDatabase migrate(String... more) {
        String[] args = {"--spring.flyway.url=" + url, "--spring.flyway.user=" + owner, "--spring.flyway.password=" + password,
                "--TLS_DIR=" + Certificates.dir("core-platform"), "--spring.main.banner-mode=off"};
        String[] all = Arrays.copyOf(args, args.length + more.length);
        System.arraycopy(more, 0, all, args.length, more.length);
        Migrate.main(all);
        return this;
    }

    public DataSource as(String user, String itsPassword) {
        Properties encrypted = new Properties();
        encrypted.setProperty("sslmode", "verify-full");
        encrypted.setProperty("sslrootcert", Certificates.authority().toString());
        DriverManagerDataSource connections = new DriverManagerDataSource(url, user, itsPassword);
        connections.setConnectionProperties(encrypted);
        return connections;
    }

    public DataSource asOwner() {
        return as(owner, password);
    }

    @Override
    public void close() {
        server.sql("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)").update();
    }
}
