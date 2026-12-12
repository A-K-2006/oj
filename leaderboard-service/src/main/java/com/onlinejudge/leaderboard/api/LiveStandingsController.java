package com.onlinejudge.leaderboard.api;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.leaderboard.api.dto.LiveStandings;
import com.onlinejudge.leaderboard.service.LiveStandingsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LiveStandingsController {

    private final LiveStandingsService live;

    public LiveStandingsController(LiveStandingsService live) {
        this.live = live;
    }

    @GetMapping("/api/contests/{id}/standings/live")
    public ApiResponse<LiveStandings> live(@PathVariable UUID id) {
        return ApiResponse.ok(live.live(id));
    }
}
