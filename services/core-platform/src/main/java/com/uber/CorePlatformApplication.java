package com.uber;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import java.security.Security;

@SpringBootApplication
@ConfigurationPropertiesScan   // binds and validates @ConfigurationProperties records such as AuthProperties
public class CorePlatformApplication {

    public static void main(String[] args) {
        // Java remembers for 10 s that a name does not exist. A container that starts has none until then.
        Security.setProperty("networkaddress.cache.negative.ttl", "1");
        SpringApplication.run(CorePlatformApplication.class, args);
    }
}
