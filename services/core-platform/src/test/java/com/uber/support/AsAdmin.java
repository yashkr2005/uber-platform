package com.uber.support;

import org.springframework.beans.factory.annotation.Qualifier;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * On a StringRedisTemplate or JdbcTemplate in a test: the login that may do everything. The
 * app has logins with few rights, in tests the same as in production. What a test does in
 * place of somebody else (the gateway, an operator, time that has passed) needs more.
 */
@Qualifier
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface AsAdmin {
}
