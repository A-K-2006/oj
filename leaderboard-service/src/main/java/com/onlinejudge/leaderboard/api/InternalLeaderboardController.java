package com.onlinejudge.leaderboard.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.security.AuthContextHolder;
import com.onlinejudge.leaderboard.api.dto.StandingsPage;
import com.onlinejudge.leaderboard.api.dto.StandingsRow;
import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.repo.StandingRepository;
import com.onlinejudge.leaderboard.service.RebuildService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/leaderboard")
public class InternalLeaderboardController {

    private final StandingRepository standings;
    private final RebuildService rebuild;

    public InternalLeaderboardController(StandingRepository standings, RebuildService rebuild) {
        this.standings = standings;
        this.rebuild = rebuild;
    }

    @GetMapping("/{id}/standings")
    public ApiResponse<StandingsPage> standings(@PathVariable UUID id,
                                                @RequestParam(defaultValue = "0") int page,
                                                @RequestParam(defaultValue = "50") int size) {
        page = Math.max(0, page);
        size = Math.min(Math.max(1, size), 200);
        Page<Standing> result = standings.findByContestId(id, PageRequest.of(page, size,
                Sort.by(Sort.Order.desc("solved"), Sort.Order.asc("penaltyMinutes"), Sort.Order.asc("userId"))));
        List<StandingsRow> rows = new ArrayList<>();
        int rank = page * size;
        for (Standing standing : result.getContent()) {
            rows.add(new StandingsRow(++rank, standing.getUserId(), standing.getSolved(),
                    standing.getPenaltyMinutes(), standing.getPerProblem()));
        }
        return ApiResponse.ok(new StandingsPage(id, page, size, result.getTotalElements(), rows));
    }

    @PostMapping("/{id}/rebuild")
    public ApiResponse<Map<String, Object>> rebuild(@PathVariable UUID id) {
        AuthContextHolder.requireAdmin();
        int count = rebuild.rebuild(id);
        return ApiResponse.ok(Map.of("contestId", id, "rebuiltRows", count));
    }
}
