package com.uber.auth.token;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.JOSEException;
import com.uber.auth.AuthProperties;
import com.uber.auth.user.UserEntity;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Issues short-lived access tokens: RS256-signed JWTs.
 *
 * <p>RS256 is asymmetric: only core-platform holds the private key, while Envoy
 * (Day 9) and the Go gateway can check a token with the public key alone,
 * without calling core-platform on every request. The key comes from
 * configuration, never generated at startup: a key made at boot would log
 * everyone out on every restart, and with two pods a token signed by one
 * would fail on the other.
 *
 * <p>Each token names its key ({@code kid}, the key's RFC 7638 thumbprint), and
 * {@link #publicJwks()} publishes the public key under that name. Several can be
 * published while one signs, so the key can be changed without logging anybody out
 * (docs/KEYS.md): Envoy and the gateway know the new one before its first token.
 */
@Component
public class AccessTokens {

    /** Claim: to which generation of the user's logins the token belongs. Missing in tokens from before Day 21: 0. */
    public static final String GENERATION = "gen";

    private final RSAKey signingKey;
    /** Of the signing key and of those being phased in or out. */
    private final JWKSet publicKeys;
    private final JwtEncoder encoder;
    private final String issuer;
    private final String audience;
    private final Duration ttl;

    public AccessTokens(AuthProperties properties) {
        this.signingKey = loadSigningKey(properties.jwtPrivateKey(), "uber.auth.jwt-private-key");
        List<JWK> all = new ArrayList<>(List.of(signingKey.toPublicJWK()));
        for (String other : properties.jwtOtherKeys()) {
            all.add(loadSigningKey(other, "uber.auth.jwt-other-keys").toPublicJWK());
        }
        this.publicKeys = new JWKSet(all);
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<SecurityContext>(new JWKSet(signingKey)));
        this.issuer = properties.issuer();
        this.audience = properties.audience();
        this.ttl = properties.accessTokenTtl();
    }

    public record Issued(String token, Duration expiresIn) {
    }

    public Issued issue(UserEntity user) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .audience(List.of(audience))
                .subject(user.getId().toString())
                .issuedAt(now)
                .expiresAt(now.plus(ttl))
                .claim("role", user.getRole().name())
                .claim("city_id", user.getCityId())
                .claim(GENERATION, user.getSessionGeneration())   // see Sessions
                .build();
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(signingKey.getKeyID()).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new Issued(token, ttl);
    }

    /** The public halves only: what tokens are checked with. */
    public JWKSet publicKeys() {
        return publicKeys;
    }

    /** The same as it is served at /.well-known/jwks.json. */
    public Map<String, Object> publicJwks() {
        return publicKeys.toJSONObject();
    }

    private static RSAKey loadSigningKey(String base64Pkcs8, String setting) {
        try {
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) rsa.generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64Pkcs8)));
            if (privateKey.getModulus().bitLength() < 2048) {
                throw new IllegalStateException(setting + " must be an RSA key of at least 2048 bits");
            }
            RSAPublicKey publicKey = (RSAPublicKey) rsa.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            return new RSAKey.Builder(publicKey)
                    .privateKey(privateKey)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256)
                    .keyIDFromThumbprint()
                    .build();
        } catch (GeneralSecurityException | JOSEException | ClassCastException | IllegalArgumentException e) {
            throw new IllegalStateException(setting + " is not a base64 PKCS#8 RSA private key", e);
        }
    }
}
