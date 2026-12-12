package com.onlinejudge.common.security;

import java.util.UUID;

public record AuthContext(UUID userId, Role role) {
}
