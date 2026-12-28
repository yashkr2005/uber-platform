package com.uber.support;

import com.github.dockerjava.api.model.Bind;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.pem.PemSslStoreBundle;
import org.springframework.boot.ssl.pem.PemSslStoreDetails;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The certificates of the stack, made for this run by the stack's own script
 * (infra/tls/issue.sh). As there, each container gets a volume with its own key. The
 * programs in this JVM (the app, the fake gateway, tests that act as somebody else) find
 * theirs in {@link #dir}.
 */
public final class Certificates {

    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    /** Name in the network = user in the container, as in infra/docker-compose.yml. */
    private static final Map<String, Integer> OWNERS = new LinkedHashMap<>(Map.of("postgres", 70, "postgres-replica", 70, "pgbouncer", 70,
            "redis", 999, "kafka", 1000, "envoy", 101, "core-platform", 0, "location-gateway", 0));
    /** The next certificate of core-platform, as it comes after 60 days. */
    public static final String RENEWED = "renewed/core-platform";
    /** Says "envoy", but somebody else has signed it. */
    public static final String IMPOSTOR = "impostor/envoy";
    private static final List<String> EXTRA = List.of(RENEWED, IMPOSTOR);
    private static final Path DIR = issue();

    private Certificates() {
    }

    /** Holds tls.crt, tls.key, tls.pem (both in one) and ca.crt of this service. */
    public static Path dir(String service) {
        return DIR.resolve(service);
    }

    public static Path authority() {
        return DIR.resolve("core-platform/ca.crt");
    }

    /**
     * Mounts what belongs to the service at /tls, and starts it with one of the stack's scripts if one is named.
     * (Not in IntegrationTest: containers start on other threads, which cannot use a class that is still being loaded.)
     */
    public static <C extends GenericContainer<?>> C give(String service, C container, String... entrypoint) {
        container.withCreateContainerCmdModifier(cmd -> {
            cmd.getHostConfig().withBinds(Bind.parse(volume(service) + ":/tls:ro"));
            if (entrypoint.length > 0) {
                cmd.withEntrypoint(entrypoint);
            }
        });
        return container;
    }

    /** For a Kafka client that acts as this service. */
    public static Map<String, Object> kafkaAs(String service, String brokers) {
        Map<String, Object> settings = new HashMap<>(Map.of("bootstrap.servers", brokers, "security.protocol", "SSL"));
        settings.putAll(Map.of("ssl.keystore.type", "PEM", "ssl.keystore.location", dir(service).resolve("tls.pem").toString(),
                "ssl.truststore.type", "PEM", "ssl.truststore.location", authority().toString()));
        return settings;
    }

    /** What the certificate is used with in this JVM. The files are read when it is asked for its keys. */
    public static SslBundle bundle(String service) {
        Path own = dir(service);
        return SslBundle.of(new PemSslStoreBundle(new PemSslStoreDetails(null, own.resolve("tls.crt").toUri().toString(), own.resolve("tls.key").toUri().toString()),
                PemSslStoreDetails.forCertificate(authority().toUri().toString())));
    }

    private static String volume(String service) {
        return "uber-it-" + RUN + "-tls-" + service;
    }

    private static Path issue() {
        var docker = DockerClientFactory.instance();
        String kafka = StackImages.of("apache/kafka");   // brings openssl; the stack takes it too
        try (var certs = new GenericContainer<>(kafka)) {
            // Testcontainers removes what carries the labels of this run at its end. The default ones alone do not say which run.
            Map<String, String> labels = new HashMap<>(DockerClientFactory.DEFAULT_LABELS);
            labels.put(DockerClientFactory.TESTCONTAINERS_SESSION_ID_LABEL, DockerClientFactory.SESSION_ID);
            OWNERS.keySet().forEach(name -> docker.client().createVolumeCmd().withName(volume(name)).withLabels(labels).exec());
            certs.withCopyFileToContainer(MountableFile.forHostPath("../../infra/tls/issue.sh"), "/issue.sh")
                    .withEnv("SERVICES", OWNERS.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(" ")))
                    .withEnv("CERT_EXTRA_NAME", docker.dockerHostIpAddress().matches("[0-9.]+") ? "" : docker.dockerHostIpAddress())
                    .withCreateContainerCmdModifier(cmd -> {
                        cmd.withUser("0:0").withEntrypoint("sh", "-ec", """
                                mkdir /authority /other-authority
                                sh /issue.sh
                                CERTS_DIR=/certs/renewed SERVICES=core-platform=0 sh /issue.sh
                                CERTS_DIR=/certs/impostor SERVICES=envoy=0 AUTHORITY_DIR=/other-authority sh /issue.sh""");
                        cmd.getHostConfig().withBinds(OWNERS.keySet().stream().map(name -> Bind.parse(volume(name) + ":/certs/" + name)).toList());
                    })
                    .withStartupCheckStrategy(new OneShotStartupCheckStrategy())
                    .start();
            Path dir = Files.createTempDirectory("uber-it-tls-");
            for (String name : Stream.concat(OWNERS.keySet().stream(), EXTRA.stream()).toList()) {
                Files.createDirectories(dir.resolve(name));
                for (String file : Arrays.asList("tls.crt", "tls.key", "tls.pem", "ca.crt")) {
                    certs.copyFileFromContainer("/certs/" + name + "/" + file, dir.resolve(name).resolve(file).toString());
                }
            }
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
