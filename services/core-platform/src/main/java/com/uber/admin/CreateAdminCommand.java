package com.uber.admin;

import com.uber.common.web.ApiException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/**
 * Creates an admin account ({@code make admin-create}) or gives an existing admin a new
 * password ({@code make admin-password}), then ends the program.
 *
 * <p>There is no request that creates an admin. Whoever could send one, could
 * also find a way to send it uninvited; whoever can run a command on the server
 * has all the power anyway. The class exists only when the setting
 * {@code uber.create-admin.phone} is given, so a normal start does not have it.
 */
@Component
@ConditionalOnProperty("uber.create-admin.phone")
class CreateAdminCommand implements ApplicationRunner {

    /** From the environment (UBER_CREATEADMIN_PHONE, ...): a command line is visible to every process. */
    @ConfigurationProperties("uber.create-admin")
    record Request(String phone, String email, String name, String password, String city, boolean onlyPassword) {
        @Override
        public String toString() {
            return "Request{}";
        }
    }

    private final Request request;
    private final AdminAccounts admins;
    private final ApplicationContext context;

    CreateAdminCommand(Request request, AdminAccounts admins, ApplicationContext context) {
        this.request = request;
        this.admins = admins;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        int exit = 0;
        try {
            if (request.onlyPassword()) {
                System.out.println("New password set, all logins ended: " + admins.resetPassword(request.phone(), request.password()));
            } else {
                String email = request.email() == null || request.email().isBlank() ? null : request.email();
                System.out.println("Admin created: " + admins.create(request.phone(), email, request.name(), request.password(), request.city()));
            }
        } catch (ApiException | IllegalArgumentException e) {
            System.out.println((request.onlyPassword() ? "No password set: " : "No admin created: ") + e.getMessage());
            exit = 1;
        }
        int code = exit;
        System.exit(SpringApplication.exit(context, () -> code));
    }
}
