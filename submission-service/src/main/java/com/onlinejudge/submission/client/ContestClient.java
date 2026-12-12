package com.onlinejudge.submission.client;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "contest-internal", url = "${judge.services.contest-url}")
public interface ContestClient {

    @GetMapping("/internal/contests/{id}/window")
    ApiResponse<ContestWindow> window(@PathVariable("id") UUID id, @RequestParam("userId") UUID userId);

    record ContestWindow(boolean allowed) {
    }
}
