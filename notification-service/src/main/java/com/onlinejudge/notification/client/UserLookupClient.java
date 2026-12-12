package com.onlinejudge.notification.client;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "user-lookup", url = "${judge.services.user-url}")
public interface UserLookupClient {

    @GetMapping("/internal/users")
    ApiResponse<List<UserLookupView>> lookup(@RequestParam("ids") List<UUID> ids);

    record UserLookupView(UUID id, String username) {
    }
}
