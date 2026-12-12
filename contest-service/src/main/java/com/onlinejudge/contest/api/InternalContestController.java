package com.onlinejudge.contest.api;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.contest.api.dto.ContestTimingResponse;
import com.onlinejudge.contest.service.ContestService;
import com.onlinejudge.contest.service.ContestWindowService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/contests")
public class InternalContestController {

    private final ContestWindowService windows;
    private final ContestService contests;

    public InternalContestController(ContestWindowService windows, ContestService contests) {
        this.windows = windows;
        this.contests = contests;
    }

    @GetMapping("/{id}/window")
    public ApiResponse<ContestWindow> window(@PathVariable UUID id, @RequestParam UUID userId) {
        return ApiResponse.ok(new ContestWindow(windows.allowed(id, userId)));
    }

    @GetMapping("/{id}")
    public ApiResponse<ContestTimingResponse> timing(@PathVariable UUID id) {
        return ApiResponse.ok(contests.timing(id));
    }

    public record ContestWindow(boolean allowed) {
    }
}
