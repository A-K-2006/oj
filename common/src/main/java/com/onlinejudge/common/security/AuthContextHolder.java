package com.onlinejudge.common.security;

import com.onlinejudge.common.exception.ForbiddenException;
import com.onlinejudge.common.exception.UnauthorizedException;

public final class AuthContextHolder {

    private static final ThreadLocal<AuthContext> CONTEXT = new ThreadLocal<>();

    private AuthContextHolder() {
    }

    public static void set(AuthContext context) {
        CONTEXT.set(context);
    }

    public static AuthContext get() {
        return CONTEXT.get();
    }

    public static AuthContext require() {
        AuthContext context = CONTEXT.get();
        if (context == null) {
            throw new UnauthorizedException("authentication required");
        }
        return context;
    }

    public static AuthContext requireAdmin() {
        AuthContext context = require();
        if (context.role() != Role.ADMIN) {
            throw new ForbiddenException("admin role required");
        }
        return context;
    }

    public static void clear() {
        CONTEXT.remove();
    }
}
