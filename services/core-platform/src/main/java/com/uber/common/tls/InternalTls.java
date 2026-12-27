package com.uber.common.tls;

import org.apache.kafka.clients.admin.AdminClientConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.HashMap;
import java.util.Map;

/**
 * Who this service is to the others, and how it knows them: its certificate and our own
 * authority (infra/tls), under the name {@value #BUNDLE} in application.yml.
 *
 * <p>A certificate is valid for 90 days and renewed after 60. Spring reads the new files,
 * and Tomcat uses them at once. Everybody else who shows it has to ask for the current one
 * with every new connection: Kafka's clients through {@link CurrentCertificate},
 * {@code GatewayClient} by itself. Otherwise a pod would run for three months and then be
 * refused everywhere on the same night.
 */
@Configuration
public class InternalTls {

    private static final Logger log = LoggerFactory.getLogger(InternalTls.class);

    public static final String BUNDLE = "internal";

    InternalTls(SslBundles bundles) {
        bundles.addBundleUpdateHandler(BUNDLE, renewed -> log.atInfo().log("certificate_renewed"));
    }

    public static SslBundle of(SslBundles bundles) {
        return bundles.getBundle(BUNDLE);
    }

    @Bean
    DefaultKafkaProducerFactoryCustomizer producersShowTheCurrentCertificate(SslBundles bundles) {
        return factory -> factory.updateConfigs(kafka(bundles));
    }

    @Bean
    DefaultKafkaConsumerFactoryCustomizer consumersShowTheCurrentCertificate(SslBundles bundles) {
        return factory -> factory.updateConfigs(kafka(bundles));
    }

    /**
     * Spring's client for questions about Kafka itself; tracing asks it for the cluster's
     * name. Boot offers nothing to customize it with. Without this one it would speak plain
     * text to a TLS port, take the answer for the length of a message, and use up the memory.
     */
    @Bean
    KafkaAdmin kafkaAdmin(KafkaProperties settings, KafkaConnectionDetails kafka, SslBundles bundles) {
        Map<String, Object> config = new HashMap<>(settings.buildAdminProperties());
        config.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getAdmin().getBootstrapServers());
        config.putAll(kafka(bundles));
        return new KafkaAdmin(config);
    }

    public static Map<String, Object> kafka(SslBundles bundles) {
        return Map.of("security.protocol", "SSL", "ssl.engine.factory.class", CurrentCertificate.class.getName(), CurrentCertificate.BUNDLES, bundles);
    }

    /** Only for the public port: the management port has no TLS and answers nothing that needs it. */
    @Bean
    @ConditionalOnBooleanProperty(name = "server.ssl.enabled", matchIfMissing = true)
    FilterRegistrationBean<KnownCallers> knownCallers(MeterRegistry meters) {
        FilterRegistrationBean<KnownCallers> filter = new FilterRegistrationBean<>(new KnownCallers(meters));
        filter.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return filter;
    }
}
