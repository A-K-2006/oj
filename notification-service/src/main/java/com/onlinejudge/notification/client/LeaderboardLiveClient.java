package com.onlinejudge.notification.client;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "leaderboard-live", url = "${judge.services.leaderboard-url}")
public interface LeaderboardLiveClient {

    @GetMapping("/api/contests/{id}/standings/live")
    ApiResponse<LiveStandingsView> live(@PathVariable("id") UUID id);
}
