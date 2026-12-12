package com.onlinejudge.worker.client;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.SubmissionStatusResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "submission-internal", url = "${judge.services.submission-url}")
public interface SubmissionClient {

    @GetMapping("/internal/submissions/{id}")
    ApiResponse<SubmissionStatusResponse> status(@PathVariable("id") UUID id);
}
