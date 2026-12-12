package com.onlinejudge.contest.client;

import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.common.api.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "leaderboard-internal", url = "${judge.services.leaderboard-url}")
public interface LeaderboardClient {

    @GetMapping("/internal/leaderboard/{id}/standings")
    ApiResponse<JsonNode> standings(@PathVariable("id") UUID id,
                                    @RequestParam("page") int page,
                                    @RequestParam("size") int size);
}
