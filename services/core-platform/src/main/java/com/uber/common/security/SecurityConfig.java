package com.uber.common.security;

import com.uber.auth.AuthProperties;
import com.uber.auth.token.AccessTokens;
import com.uber.auth.token.Sessions;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import com.uber.common.web.ProblemResponses;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

/**
 * Who may call what. Every request needs a valid access token, except:
 * phone verification, sign-up, login, refresh and logout; the public key (JWKS); and the actuator
 * endpoints, which live only on the management port 8081 that Envoy never
 * routes.
 *
 * <p>Stateless: no HTTP session, no cookies, so no CSRF token is needed (CSRF
 * abuses cookies a browser sends on its own; a bearer token is never sent
 * automatically).
 */
@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, JwtDecoder jwtDecoder, JsonMapper json) throws Exception {
        AuthenticationEntryPoint unauthenticated = (request, response, e) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            ProblemResponses.write(response, json, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "A valid access token is required (Authorization: Bearer <token>)");
        };
        AccessDeniedHandler forbidden = (request, response, e) ->
                ProblemResponses.write(response, json, HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");

        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(EndpointRequest.toAnyEndpoint()).permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/otp/request", "/api/v1/auth/otp/verify",
                                "/api/v1/auth/register", "/api/v1/auth/register/driver", "/api/v1/auth/login", "/api/v1/auth/login/code",
                                "/api/v1/auth/password/forgot", "/api/v1/auth/password/reset",
                                "/api/v1/auth/refresh", "/api/v1/auth/logout").permitAll()
                        .requestMatchers(HttpMethod.GET, "/.well-known/jwks.json").permitAll()
                        // The payment provider has no token of ours: its messages are signed (PaymentWebhookController).
                        .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/payments").permitAll()
                        .requestMatchers("/error").permitAll()
                        // The role in the token. For admins the account is checked as well: see AdminAccess.
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/driver/**").hasRole("DRIVER")
                        .requestMatchers("/api/v1/quotes", "/api/v1/trips", "/api/v1/trips/*/pin", "/api/v1/trips/*/pay").hasRole("RIDER")
                        .requestMatchers("/api/v1/me/trips", "/api/v1/trips/*/rating", "/api/v1/trips/*/receipt",
                                "/api/v1/trips/*/ride-check", "/api/v1/trips/*/call").hasAnyRole("RIDER", "DRIVER")
                        .requestMatchers("/api/v1/trips/*/arrive", "/api/v1/trips/*/start", "/api/v1/trips/*/complete").hasRole("DRIVER")
                        // Every other trip call: the rider or the driver of that very trip (Trips checks it).
                        .anyRequest().authenticated())
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .jwt(jwt -> jwt.decoder(jwtDecoder).jwtAuthenticationConverter(roleFromClaim()))
                        .authenticationEntryPoint(unauthenticated)
                        .accessDeniedHandler(forbidden))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(unauthenticated)
                        .accessDeniedHandler(forbidden));
        return http.build();
    }

    /**
     * Accepts only tokens signed with our key (RS256, no "none", no HMAC with the
     * public key as secret), issued by us, for our apps, not expired, and of a login
     * that has not been ended since.
     */
    @Bean
    JwtDecoder jwtDecoder(AccessTokens accessTokens, AuthProperties properties, Sessions sessions) {
        // More than one key only while it is being changed. The token names its key; it does not choose how it is checked.
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, new ImmutableJWKSet<>(accessTokens.publicKeys())));
        processor.setJWTClaimsSetVerifier((claims, context) -> { });   // the validators below do that
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(processor);
        OAuth2TokenValidator<Jwt> audience = new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                aud -> aud != null && aud.contains(properties.audience()));
        OAuth2TokenValidator<Jwt> loginGoesOn = token -> sessions.isOver(token.getSubject(), generation(token))
                ? OAuth2TokenValidatorResult.failure(new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "This login has been ended", null))
                : OAuth2TokenValidatorResult.success();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(properties.issuer()), audience, loginGoesOn));
        return decoder;
    }

    /** Of the logins of its user, see {@link Sessions}. */
    public static long generation(Jwt token) {
        return token.getClaim(AccessTokens.GENERATION) instanceof Number number ? number.longValue() : 0;
    }

    /** The "role" claim (RIDER, DRIVER, ADMIN) becomes ROLE_RIDER etc. for later authorization rules. */
    private static JwtAuthenticationConverter roleFromClaim() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("role");
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }
}
