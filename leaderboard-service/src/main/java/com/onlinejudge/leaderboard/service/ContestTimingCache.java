package com.onlinejudge.leaderboard.service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.client.ContestTimingClient;
import feign.FeignException;
import org.springframework.stereotype.Component;

@Component
public class ContestTimingCache {

    private final ContestTimingClient client;
    // contest timing is immutable (no update endpoint), so entries never need eviction
    private final Map<UUID, ContestTiming> cache = new ConcurrentHashMap<>();

    public ContestTimingCache(ContestTimingClient client) {
        this.client = client;
    }

    public ContestTiming get(UUID contestId) {
        ContestTiming cached = cache.get(contestId);
        if (cached != null) {
            return cached;
        }
        ApiResponse<ContestTiming> response;
        try {
            response = client.timing(contestId);
        } catch (FeignException.NotFound e) {
            throw new NotFoundException("contest not found");
        } catch (FeignException e) {
            throw new ServiceUnavailableException("contest-service unavailable");
        }
        if (response == null || response.getData() == null) {
            throw new ServiceUnavailableException("contest-service unavailable");
        }
        cache.put(contestId, response.getData());
        return response.getData();
    }
}
