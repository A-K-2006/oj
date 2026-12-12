package com.onlinejudge.notification.client;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "submission-events", url = "${judge.services.submission-url}")
public interface SubmissionEventsClient {

    @GetMapping("/internal/submissions/{id}/events")
    ApiResponse<SubmissionEventsView> events(@PathVariable("id") UUID id);
}
