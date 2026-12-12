package com.onlinejudge.auth.client;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.AuthenticatedUser;
import com.onlinejudge.common.client.CredentialsRequest;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "user-internal", url = "${judge.services.user-url}")
public interface UserClient {

    @PostMapping("/internal/users/authenticate")
    ApiResponse<AuthenticatedUser> authenticate(@RequestBody CredentialsRequest request);
}
