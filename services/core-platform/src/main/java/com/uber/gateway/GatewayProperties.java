package com.uber.gateway;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMax;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Settings under {@code uber.gateway} (application.yml).
 *
 * @param address        any location-gateway pod, host:port: for calls that every pod can answer, if the driver's own does not
 * @param grpcToken      what the gateway wants to see with every call
 * @param timeout        for one whole call to a pod we are connected to
 * @param connectTimeout for one whole call to a pod we have to connect to first
 */
@ConfigurationProperties("uber.gateway")
@Validated
public record GatewayProperties(@NotBlank String address, @NotBlank String grpcToken,
                                @NotNull @DurationMin(millis = 50) @DurationMax(seconds = 1) Duration timeout,
                                @NotNull @DurationMin(millis = 50) @DurationMax(seconds = 3) Duration connectTimeout) {

    /** Without the token: settings end up in logs. */
    @Override
    public String toString() {
        return "GatewayProperties[address=" + address + ", timeout=" + timeout + ", connectTimeout=" + connectTimeout + "]";
    }
}
