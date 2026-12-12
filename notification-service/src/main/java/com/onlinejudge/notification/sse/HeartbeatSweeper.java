package com.onlinejudge.notification.sse;

import java.time.Instant;
import java.util.Map;

import com.onlinejudge.notification.client.ContestTimingView;
import com.onlinejudge.notification.config.SseProperties;
import com.onlinejudge.notification.service.ContestTimingCache;
import com.onlinejudge.notification.service.StandingsBroadcaster;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HeartbeatSweeper {

    private static final Logger log = LoggerFactory.getLogger(HeartbeatSweeper.class);

    private final SseRegistry registry;
    private final ContestTimingCache timings;
    private final StandingsBroadcaster broadcaster;
    private final SseProperties props;

    public HeartbeatSweeper(SseRegistry registry, ContestTimingCache timings,
                            StandingsBroadcaster broadcaster, SseProperties props) {
        this.registry = registry;
        this.timings = timings;
        this.broadcaster = broadcaster;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${judge.sse.heartbeat-ms:15000}")
    public void sweep() {
        Instant now = Instant.now();
        for (EmitterHandle handle : registry.snapshot()) {
            handle.comment("hb");
            if (handle.closed) {
                registry.remove(handle);
                continue;
            }
            if (handle.kind != EmitterHandle.Kind.STANDINGS) {
                continue;
            }
            try {
                ContestTimingView timing = timings.get(handle.targetId);
                boolean frozen = timing.frozenAt(now);
                // freeze/end boundaries emit no Redis message — detect flips lazily here
                if (handle.lastFrozen != null && handle.lastFrozen != frozen) {
                    handle.send(frozen ? "freeze" : "unfreeze", Map.of("contestId", handle.targetId.toString()), null);
                    broadcaster.refresh(handle, true);
                }
                handle.lastFrozen = frozen;
                if (now.isAfter(timing.endTime().plusSeconds(props.contestGraceSeconds()))) {
                    handle.byeAndComplete("contest ended");
                }
            } catch (Exception e) {
                log.warn("standings sweep failed for contest {}", handle.targetId, e);
            }
        }
    }
}
