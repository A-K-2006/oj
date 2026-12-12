package com.onlinejudge.auth.api.dto;

public record StreamTokenResponse(String streamToken, long expiresIn) {
}
