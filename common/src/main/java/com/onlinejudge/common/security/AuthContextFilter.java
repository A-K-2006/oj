package com.onlinejudge.common.security;

import java.io.IOException;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Resolves the caller either from gateway-forwarded identity headers (X-User-Id /
 * X-User-Role) or, when called directly (local dev, tests), from a Bearer JWT.
 * Services must only be reachable through the gateway in production: the forwarded
 * headers are trusted unconditionally, so direct exposure would allow spoofing.
 */
@Component
@Order(3)
public class AuthContextFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final ObjectMapper objectMapper;

    public AuthContextFilter(JwtService jwtService, ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            String userIdHeader = request.getHeader("X-User-Id");
            String authorization = request.getHeader("Authorization");
            AuthContext context = null;
            if (userIdHeader != null && !userIdHeader.isBlank()) {
                try {
                    context = new AuthContext(UUID.fromString(userIdHeader), Role.valueOf(request.getHeader("X-User-Role")));
                } catch (RuntimeException e) {
                    reject(response, "invalid identity headers");
                    return;
                }
            } else if (authorization != null && authorization.startsWith("Bearer ")) {
                try {
                    context = jwtService.parse(authorization.substring(7));
                } catch (ApiException e) {
                    reject(response, e.getMessage());
                    return;
                }
            }
            if (context != null) {
                AuthContextHolder.set(context);
            }
            chain.doFilter(request, response);
        } finally {
            AuthContextHolder.clear();
        }
    }

    private void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.fail("UNAUTHORIZED", message)));
    }
}
