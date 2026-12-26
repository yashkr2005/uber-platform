package com.uber.admin;

import com.uber.common.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.UUID;

/**
 * The second lock on /api/v1/admin/**. SecurityConfig has already checked the
 * role in the token, but a token stays valid for up to 15 minutes after the
 * account was disabled. For riders that is acceptable; an admin who has just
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
        UUID id = UUID.fromString(request.getUserPrincipal().getName());   // the "sub" of the verified token
        boolean admin = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM users
                                       WHERE id = :id AND role = 'ADMIN' AND is_active AND deleted_at IS NULL)""")
                .param("id", id).query(Boolean.class).single();
        if (!admin) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
        return true;
    }
}
