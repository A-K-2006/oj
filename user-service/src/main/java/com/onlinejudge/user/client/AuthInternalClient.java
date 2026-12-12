package com.onlinejudge.user.client;

import com.onlinejudge.common.client.RevokeAllRequest;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "auth-internal", url = "${judge.services.auth-url}")
public interface AuthInternalClient {

    @PostMapping("/internal/auth/revoke-all")
    void revokeAll(@RequestBody RevokeAllRequest request);
}
