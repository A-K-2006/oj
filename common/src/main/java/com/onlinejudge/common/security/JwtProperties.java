package com.onlinejudge.common.security;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "judge.jwt")
public record JwtProperties(String secret, Duration accessTtl, String issuer) {

    public JwtProperties {
        if (accessTtl == null) {
            accessTtl = Duration.ofMinutes(15);
        }
        if (issuer == null || issuer.isBlank()) {
            issuer = "judge-auth";
        }
    }
}
