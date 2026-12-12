package com.onlinejudge.auth.api;

import com.onlinejudge.auth.service.AuthService;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.RevokeAllRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/auth")
public class InternalAuthController {

    private final AuthService authService;

    public InternalAuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/revoke-all")
    public ApiResponse<Void> revokeAll(@RequestBody RevokeAllRequest request) {
        authService.revokeAll(request.userId());
        return ApiResponse.ok();
    }
}
