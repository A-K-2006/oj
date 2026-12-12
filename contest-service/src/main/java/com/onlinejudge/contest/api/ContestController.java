package com.onlinejudge.contest.api;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.common.security.AuthContextHolder;
import com.onlinejudge.contest.api.dto.ContestDetail;
import com.onlinejudge.contest.api.dto.ContestView;
import com.onlinejudge.contest.api.dto.CreateContestRequest;
import com.onlinejudge.contest.client.LeaderboardClient;
import com.onlinejudge.contest.service.ContestService;
import feign.FeignException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/contests")
public class ContestController {

    private final ContestService contests;
    private final LeaderboardClient leaderboard;

    public ContestController(ContestService contests, LeaderboardClient leaderboard) {
        this.contests = contests;
        this.leaderboard = leaderboard;
    }

    @GetMapping
    public ApiResponse<List<ContestView>> list() {
        return ApiResponse.ok(contests.list());
    }

    @GetMapping("/{id}")
    public ApiResponse<ContestDetail> detail(@PathVariable UUID id) {
        return ApiResponse.ok(contests.detail(id));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ContestView> create(@Valid @RequestBody CreateContestRequest request) {
        AuthContextHolder.requireAdmin();
        return ApiResponse.ok(contests.create(request));
    }

    @PostMapping("/{id}/register")
    public ApiResponse<Void> register(@PathVariable UUID id) {
        contests.register(id, AuthContextHolder.require().userId());
        return ApiResponse.ok();
    }

    @GetMapping("/{id}/standings")
    public ApiResponse<JsonNode> standings(@PathVariable UUID id,
                                           @RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "50") int size) {
        ApiResponse<JsonNode> response;
        try {
            response = leaderboard.standings(id, page, size);
        } catch (FeignException e) {
            throw new ServiceUnavailableException("leaderboard-service unavailable");
        }
        if (response == null || !response.isSuccess()) {
            throw new ServiceUnavailableException("leaderboard-service unavailable");
        }
        return ApiResponse.ok(response.getData());
    }
}
