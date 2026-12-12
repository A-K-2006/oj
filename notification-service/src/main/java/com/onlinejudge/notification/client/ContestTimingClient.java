package com.onlinejudge.notification.client;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "contest-timing", url = "${judge.services.contest-url}")
public interface ContestTimingClient {

    @GetMapping("/internal/contests/{id}")
    ApiResponse<ContestTimingView> timing(@PathVariable("id") UUID id);
}
