package com.onlinejudge.common.client;

import java.util.UUID;

import com.onlinejudge.common.security.Role;

public record AuthenticatedUser(UUID userId, String username, Role role) {
}
