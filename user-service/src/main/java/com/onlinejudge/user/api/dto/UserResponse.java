package com.onlinejudge.user.api.dto;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.common.security.Role;
import com.onlinejudge.user.domain.User;

public record UserResponse(UUID id, String email, String username, Role role, boolean emailVerified, Instant createdAt) {

    public static UserResponse from(User user) {
        return new UserResponse(user.getId(), user.getEmail(), user.getUsername(), user.getRole(),
                user.isEmailVerified(), user.getCreatedAt());
    }
}
