package com.uber.admin;

import com.uber.common.security.SecurityConfig;
import com.uber.common.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.UUID;

/**
 * The second lock on /api/v1/admin/**. SecurityConfig has already checked the
 * role in the token, and that this login was not ended, but the latter only as
 * long as Redis answers. For riders that is good enough; an admin who has just
 * been dismissed must not approve one more driver. So the account itself is
 * looked up on every call. It guards the path, not single methods: a new admin
 * endpoint cannot forget it.
 */
@Configuration
public class AdminAccess implements WebMvcConfigurer, HandlerInterceptor {

    private final JdbcClient jdbc;

    public AdminAccess(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/v1/admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Jwt token = ((JwtAuthenticationToken) request.getUserPrincipal()).getToken();
        boolean admin = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM users
                                       WHERE id = :id AND role = 'ADMIN' AND is_active AND deleted_at IS NULL
                                         AND session_generation = :generation)""")
                .param("id", UUID.fromString(token.getSubject())).param("generation", SecurityConfig.generation(token)).query(Boolean.class).single();
        if (!admin) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
        return true;
    }
}
