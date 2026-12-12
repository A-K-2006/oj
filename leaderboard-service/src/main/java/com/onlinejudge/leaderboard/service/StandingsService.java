package com.onlinejudge.leaderboard.service;

import java.time.Instant;

import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.repo.ProcessedEventRepository;
import com.onlinejudge.leaderboard.repo.StandingRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StandingsService {

    private final StandingRepository standings;
    private final ProcessedEventRepository processedEvents;

    public StandingsService(StandingRepository standings, ProcessedEventRepository processedEvents) {
        this.standings = standings;
        this.processedEvents = processedEvents;
    }

    @Transactional
    public Standing handle(LeaderboardUpdate event, ContestTiming timing) {
        if (processedEvents.record(event.eventId()) == 0) {
            return null;
        }
        standings.insertStub(event.contestId(), event.userId());
        Standing standing = standings.findForUpdate(event.contestId(), event.userId()).orElseThrow();
        boolean changed = ScoringEngine.apply(standing, event, timing.startTime(), Instant.now());
        return changed ? standing : null;
    }
}
