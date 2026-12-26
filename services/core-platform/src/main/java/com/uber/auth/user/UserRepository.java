package com.uber.auth.user;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<UserEntity, UUID> {

    /** Served by the partial unique index uq_users_phone_hash_live (live accounts only). */
    boolean existsByPhoneHashAndDeletedAtIsNull(String phoneHash);

    Optional<UserEntity> findByPhoneHashAndDeletedAtIsNull(String phoneHash);

    Optional<UserEntity> findByIdAndDeletedAtIsNull(UUID id);

    /** Served by uq_users_email_hash_live. */
    boolean existsByEmailHashAndDeletedAtIsNull(String emailHash);
}
