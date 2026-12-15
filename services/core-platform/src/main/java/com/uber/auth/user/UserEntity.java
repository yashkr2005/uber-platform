package com.uber.auth.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

/**
 * A row of the V1 {@code users} table. Hibernate only validates the mapping
 * (ddl-auto: validate); Flyway owns the table.
 *
 * <p>No setters: a user is created through {@link #newRider} and changed only by
 * methods that mean something. created_at is filled by the database and
 * updated_at by its trigger, so neither is written from here.
 */
@Entity
@Table(name = "users")
public class UserEntity {

    @Id
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 20)
    private Role role;

    @Column(name = "phone_hash", nullable = false, length = 64)
    private String phoneHash;

    @Column(name = "phone_encrypted", nullable = false)
    private byte[] phoneEncrypted;

    @Column(name = "pii_key_version", nullable = false)
    private short piiKeyVersion;

    @Column(name = "full_name", nullable = false, length = 120)
    private String fullName;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Column(name = "city_id", nullable = false, length = 32)
    private String cityId;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    /** Optimistic locking. null until saved, which tells Spring Data the row is new. */
    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    protected UserEntity() {
        // for Hibernate
    }

    /** Public sign-up always creates a RIDER: the role never comes from the request. */
    public static UserEntity newRider(UUID id, String phoneHash, byte[] phoneEncrypted, short piiKeyVersion,
                                      String fullName, String passwordHash, String cityId) {
        UserEntity user = new UserEntity();
        user.id = id;
        user.role = Role.RIDER;
        user.phoneHash = phoneHash;
        user.phoneEncrypted = phoneEncrypted;
        user.piiKeyVersion = piiKeyVersion;
        user.fullName = fullName;
        user.passwordHash = passwordHash;
        user.cityId = cityId;
        return user;
    }

    public UUID getId() {
        return id;
    }

    public Role getRole() {
        return role;
    }

    public String getFullName() {
        return fullName;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getCityId() {
        return cityId;
    }

    public boolean isActive() {
        return active;
    }

    /** Never prints personal data or the password hash, even by accident in a log. */
    @Override
    public String toString() {
        return "UserEntity{id=" + id + ", role=" + role + ", cityId=" + cityId + "}";
    }
}
