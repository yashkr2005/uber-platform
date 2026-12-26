package com.uber.driver.api;

import com.uber.auth.AuthService;
import com.uber.auth.api.AuthDtos.AuthResponse;
import com.uber.auth.crypto.PhoneNumbers;
import com.uber.auth.user.Accounts.NewAccount;
import com.uber.auth.user.Role;
import com.uber.driver.Application;
import com.uber.driver.Drivers;
import com.uber.driver.api.DriverDtos.ApplicationRequest;
import com.uber.driver.api.DriverDtos.AvailabilityRequest;
import com.uber.driver.api.DriverDtos.DriverProfile;
import com.uber.driver.api.DriverDtos.DriverRegisterRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The driver app. Except for the sign-up, every call needs a token of the role
 * DRIVER (SecurityConfig), and none takes a driver ID: "which driver" is always
 * the one in the token, so nobody can ask for or change somebody else.
 */
@RestController
public class DriverController {

    private final AuthService auth;
    private final Drivers drivers;
    private final PhoneNumbers hasher;

    public DriverController(AuthService auth, Drivers drivers, PhoneNumbers hasher) {
        this.auth = auth;
        this.drivers = drivers;
        this.hasher = hasher;
    }

    /** Step 3 of the sign-up for drivers (steps 1 and 2 as for riders: AuthController). Going online needs an approval. */
    @PostMapping("/api/v1/auth/register/driver")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse register(@Valid @RequestBody DriverRegisterRequest request) {
        Application application = Application.of(request.vehicleTier(), request.vehiclePlate(), request.vehicleModel(),
                request.licenseNumber(), hasher);
        return auth.register(new NewAccount(request.phone(), request.email(), request.fullName(), request.password(), request.cityId()),
                request.verificationToken(), request.emailVerificationToken(), Role.DRIVER, user -> drivers.apply(user.getId(), user.getCityId(), application));
    }

    @GetMapping("/api/v1/driver")
    public DriverProfile profile(@AuthenticationPrincipal Jwt token) {
        return DriverProfile.of(drivers.get(id(token)));
    }

    /** Corrects an application that waits or was refused. */
    @PutMapping("/api/v1/driver/application")
    public DriverProfile correct(@AuthenticationPrincipal Jwt token, @Valid @RequestBody ApplicationRequest request) {
        return DriverProfile.of(drivers.correct(id(token), Application.of(request.vehicleTier(), request.vehiclePlate(),
                request.vehicleModel(), request.licenseNumber(), hasher)));
    }

    /**
     * Start or end of the shift. The app also calls this again when the gateway
     * answers a position with NOT_ONLINE.
     */
    @PutMapping("/api/v1/driver/availability")
    public DriverProfile availability(@AuthenticationPrincipal Jwt token, @Valid @RequestBody AvailabilityRequest request) {
        return DriverProfile.of(request.online() ? drivers.goOnline(id(token)) : drivers.goOffline(id(token)));
    }

    private static UUID id(Jwt token) {
        return UUID.fromString(token.getSubject());
    }
}
