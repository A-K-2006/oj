package com.onlinejudge.notification.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.notification.client.LeaderboardLiveClient;
import com.onlinejudge.notification.client.LiveStandingsView;
import com.onlinejudge.notification.sse.EmitterHandle;
import com.onlinejudge.notification.sse.SseRegistry;
import feign.FeignException;
import org.springframework.stereotype.Component;

@Component
public class StandingsBroadcaster {

    private final LeaderboardLiveClient leaderboard;
    private final UsernameCache usernames;
    private final SseRegistry registry;

    public StandingsBroadcaster(LeaderboardLiveClient leaderboard, UsernameCache usernames, SseRegistry registry) {
        this.leaderboard = leaderboard;
        this.usernames = usernames;
        this.registry = registry;
    }

    public Map<String, Object> snapshot(UUID contestId) {
        ApiResponse<LiveStandingsView> response;
        try {
            response = leaderboard.live(contestId);
        } catch (FeignException e) {
            throw new ServiceUnavailableException("leaderboard-service unavailable");
        }
        if (response == null || response.getData() == null) {
            throw new ServiceUnavailableException("leaderboard-service unavailable");
        }
        LiveStandingsView view = response.getData();
        Map<UUID, String> names = usernames.resolve(view.rows().stream().map(LiveStandingsView.RowView::userId).toList());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (LiveStandingsView.RowView row : view.rows()) {
            Map<String, Object> enriched = new LinkedHashMap<>();
            enriched.put("rank", row.rank());
            enriched.put("userId", row.userId());
            enriched.put("username", names.get(row.userId()));
            enriched.put("solved", row.solved());
            enriched.put("penaltyMinutes", row.penaltyMinutes());
            enriched.put("perProblem", row.perProblem());
            rows.add(enriched);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contestId", contestId);
        out.put("version", view.version());
        out.put("frozen", view.frozen());
        out.put("rows", rows);
        return out;
    }

    public void broadcast(UUID contestId) {
        List<EmitterHandle> targets = registry.forTarget(EmitterHandle.Kind.STANDINGS, contestId);
        if (targets.isEmpty()) {
            return;
        }
        Map<String, Object> snap = snapshot(contestId);
        for (EmitterHandle handle : targets) {
            sendSnapshot(handle, snap, false);
        }
    }

    public void refresh(EmitterHandle handle, boolean force) {
        sendSnapshot(handle, snapshot(handle.targetId), force);
    }

    public void sendSnapshot(EmitterHandle handle, Map<String, Object> snap, boolean force) {
        long version = ((Number) snap.get("version")).longValue();
        synchronized (handle.lock) {
            if (handle.closed || (!force && version <= handle.lastVersion)) {
                return;
            }
            if (handle.send("standings", snap, String.valueOf(version))) {
                handle.lastVersion = version;
                handle.lastFrozen = (Boolean) snap.get("frozen");
            }
        }
    }
}
