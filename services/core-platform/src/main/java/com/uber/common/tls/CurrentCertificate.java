package com.uber.common.tls;

import org.apache.kafka.common.security.auth.SslEngineFactory;
import org.springframework.boot.ssl.SslBundles;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import java.security.KeyStore;
import java.util.Map;
import java.util.Set;

/**
 * Gives Kafka's clients the certificate that is valid now, with every new connection.
 * Spring's own class for this keeps the one from the start of the program.
 *
 * <p>Kafka creates it by its name and hands it the settings, so what it needs comes in there.
 */
public class CurrentCertificate implements SslEngineFactory {

    static final String BUNDLES = "uber.ssl.bundles";

    private SslBundles bundles;

    @Override
    public void configure(Map<String, ?> settings) {
        this.bundles = (SslBundles) settings.get(BUNDLES);
    }

    @Override
    public SSLEngine createClientSslEngine(String host, int port, String endpointIdentification) {
        SSLEngine engine = InternalTls.of(bundles).createSslContext().createSSLEngine(host, port);
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        parameters.setProtocols(new String[]{"TLSv1.3"});
        parameters.setEndpointIdentificationAlgorithm("HTTPS");   // the certificate must carry the name we have called
        engine.setSSLParameters(parameters);
        return engine;
    }

    @Override
    public SSLEngine createServerSslEngine(String host, int port) {
        throw new UnsupportedOperationException("a client only");
    }

    /** Asked when settings change while a client runs, which nobody does here. */
    @Override
    public boolean shouldBeRebuilt(Map<String, Object> next) {
        return false;
    }

    @Override
    public Set<String> reconfigurableConfigs() {
        return Set.of();
    }

    @Override
    public KeyStore keystore() {
        return InternalTls.of(bundles).getStores().getKeyStore();
    }

    @Override
    public KeyStore truststore() {
        return InternalTls.of(bundles).getStores().getTrustStore();
    }

    @Override
    public void close() {
        // nothing is held
    }
}
