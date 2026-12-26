package com.uber.admin;

import com.uber.auth.user.UserEntity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** The ops app: find an account, block it, let it in again. Admins only (SecurityConfig and AdminAccess). */
@RestController
@RequestMapping("/api/v1/admin/users")
public class AdminUserController {

    private static final Logger log = LoggerFactory.getLogger(AdminUserController.class);

    private final UserBlocks blocks;
    private final AuditLog audit;

    public AdminUserController(UserBlocks blocks, AuditLog audit) {
        this.blocks = blocks;
        this.audit = audit;
    }

    public record SearchRequest(@NotBlank @Size(max = 32) String phone) {
        @Override
        public String toString() {
            return "SearchRequest{}";
        }
    }

    public record ReasonRequest(
            @NotBlank @Size(max = 500) @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters") String reason) {
    }

    /** Without phone number and e-mail address: ops does not need them to decide. */
    public record User(UUID userId, String role, String fullName, String cityId, boolean active, List<AuditLog.Entry> history) {
    }

    /** A POST: what is in a URL ends up in logs. */
    @PostMapping("/search")
    public User search(@AuthenticationPrincipal Jwt token, @Valid @RequestBody SearchRequest request) {
        return viewed(token, blocks.byPhone(request.phone()));
    }

    @GetMapping("/{id}")
    public User details(@AuthenticationPrincipal Jwt token, @PathVariable UUID id) {
        return viewed(token, blocks.get(id));
    }

    @PostMapping("/{id}/block")
    public User block(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody ReasonRequest request) {
        return of(blocks.block(UUID.fromString(token.getSubject()), id, request.reason()));
    }

    @PostMapping("/{id}/unblock")
    public User unblock(@AuthenticationPrincipal Jwt token, @PathVariable UUID id, @Valid @RequestBody ReasonRequest request) {
        return of(blocks.unblock(UUID.fromString(token.getSubject()), id, request.reason()));
    }

    private User viewed(Jwt token, UserEntity user) {
        log.atInfo().addKeyValue("admin_id", token.getSubject()).addKeyValue("user_id", user.getId()).log("user_viewed_by_admin");
        return of(user);
    }

    private User of(UserEntity user) {
        return new User(user.getId(), user.getRole().name(), user.getFullName(), user.getCityId(), user.isActive(), audit.about(user.getId(), 50));
    }
}
