package com.onlinejudge.auth.api;

import com.onlinejudge.auth.api.dto.LoginRequest;
import com.onlinejudge.auth.api.dto.LogoutRequest;
import com.onlinejudge.auth.api.dto.RefreshRequest;
import com.onlinejudge.auth.api.dto.StreamTokenResponse;
import com.onlinejudge.auth.api.dto.TokenResponse;
import com.onlinejudge.auth.service.AuthService;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.security.AuthContextHolder;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ApiResponse<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
        return ApiResponse.ok(authService.login(request));
    }

    @PostMapping("/refresh")
    public ApiResponse<TokenResponse> refresh(@Valid @RequestBody RefreshRequest request) {
        return ApiResponse.ok(authService.refresh(request.refreshToken()));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@Valid @RequestBody LogoutRequest request) {
        authService.logout(request.refreshToken());
        return ApiResponse.ok();
    }

    @PostMapping("/stream-token")
    public ApiResponse<StreamTokenResponse> streamToken() {
        return ApiResponse.ok(authService.streamToken(AuthContextHolder.require().userId()));
    }
}
