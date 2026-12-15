package com.uber.auth.api;

import com.uber.auth.token.AccessTokens;
import com.uber.auth.user.UserProfiles;
import com.uber.auth.user.UserProfiles.PublicProfile;
import com.uber.common.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
public class UserController {

    private final UserProfiles profiles;
    private final AccessTokens accessTokens;

    public UserController(UserProfiles profiles, AccessTokens accessTokens) {
        this.profiles = profiles;
        this.accessTokens = accessTokens;
    }

    /**
     * A user's public card (first name, role, city), for a valid access token
     * only. An ID that does not exist is answered by the Bloom filter, not the
     * database.
     */
    @GetMapping("/api/v1/users/{id}")
    public PublicProfile profile(@PathVariable UUID id) {
        return profiles.find(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "No such user"));
    }

    /**
     * Public key for checking access tokens (JWK Set). Not routed by Envoy:
     * Envoy (Day 9) and the Go gateway fetch it from core-platform directly.
     */
    @GetMapping("/.well-known/jwks.json")
    public Map<String, Object> jwks() {
        return accessTokens.publicJwks();
    }
}
