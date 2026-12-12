package com.onlinejudge.auth.api.dto;

public record TokenResponse(String accessToken, String refreshToken, long expiresIn) {
}
