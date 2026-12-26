package com.uber.auth.risk;

import com.uber.auth.AuthProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.util.Optional;
import java.util.Set;

/**
 * Checks a Cloudflare Turnstile token with Cloudflare's siteverify API. Each token
 * is single-use and short-lived; Cloudflare enforces both.
 *
 * <p>Fails closed: if Cloudflare is slow (over the timeout, 1.5 s by default) or
 * unreachable, the answer is "not verified". Only requests for an SMS code and
 * logins that already look suspicious get here, so blocking them for a moment is
 * the safe side.
 *
 * <p>Refuses to start with one of Cloudflare's published test secrets unless
 * {@code uber.auth.dev-integrations-allowed} is true (local runs and tests only):
 * with those, every token passes (or every token fails), so a deployment that
 * picked one up by mistake would have no CAPTCHA at all. An explicit opt-in is
 * safer than checking for a "prod" profile, which fails open when someone
 * forgets to set it.
 */
@Component
public class CaptchaVerifier {

    private static final Logger log = LoggerFactory.getLogger(CaptchaVerifier.class);

    /** https://developers.cloudflare.com/turnstile/troubleshooting/testing/ (always pass, always fail, token spent). */
    static final Set<String> CLOUDFLARE_TEST_SECRETS = Set.of(
            "1x0000000000000000000000000000000AA",
            "2x0000000000000000000000000000000AA",
            "3x0000000000000000000000000000000AA");

    /** Not a real token: Cloudflare answers "no", which is all warmUp() needs. */
    private static final String WARM_UP = "warm-up";

    private final RestClient client;
    private final AuthProperties.Captcha config;

    public CaptchaVerifier(AuthProperties properties, RestClient.Builder builder) {
        this.config = properties.captcha();
        if (CLOUDFLARE_TEST_SECRETS.contains(config.secretKey()) && !properties.devIntegrationsAllowed()) {
            throw new IllegalStateException("uber.auth.captcha.secret-key is a Cloudflare test secret, which makes "
                    + "every CAPTCHA pass or fail by itself. Set the real secret, or set "
                    + "uber.auth.dev-integrations-allowed=true (local development only).");
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(config.timeout()).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(config.timeout());
        this.client = builder.requestFactory(requests).build();
    }

    record SiteVerifyResponse(boolean success) {
    }

    /**
     * Opens the connection to Cloudflare before the pod gets requests. The first
     * call of a new JVM has to load and set up TLS and can take longer than the
     * timeout: without this, the first people after every deploy were told to
     * complete the CAPTCHA they had just completed.
     */
    @EventListener(ApplicationStartedEvent.class)
    void warmUp() {
        for (int i = 0; i < 3 && ask(WARM_UP, "127.0.0.1").isEmpty(); i++) {
            // Cloudflare may be down: the pod starts anyway, verify() fails closed.
        }
    }

    public boolean verify(String token, String clientAddress) {
        if (token == null || token.isBlank() || token.length() > 2048) {
            return false;
        }
        return ask(token, clientAddress).orElse(false);
    }

    /** Empty: Cloudflare did not answer in time. */
    private Optional<Boolean> ask(String token, String clientAddress) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("secret", config.secretKey());
        form.add("response", token);
        form.add("remoteip", clientAddress);
        try {
            SiteVerifyResponse response = client.post()
                    .uri(config.verifyUrl())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(SiteVerifyResponse.class);
            return Optional.of(response != null && response.success());
        } catch (RestClientException e) {
            // Only the error type: a message could echo the request.
            log.atWarn().addKeyValue("error", e.getClass().getSimpleName()).log("captcha_verify_unavailable");
            return Optional.empty();
        }
    }
}
