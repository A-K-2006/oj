package com.onlinejudge.worker.client;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.client.InternalTestSetMetadata;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "problem-internal", url = "${judge.services.problem-url}")
public interface ProblemClient {

    @GetMapping("/internal/problems/{id}")
    ApiResponse<InternalProblemMetadata> problem(@PathVariable("id") UUID id);

    @GetMapping("/internal/test-sets/{id}")
    ApiResponse<InternalTestSetMetadata> testSet(@PathVariable("id") UUID id);
}
