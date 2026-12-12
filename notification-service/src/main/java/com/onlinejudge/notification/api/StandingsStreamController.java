package com.onlinejudge.notification.api;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.notification.client.ContestTimingView;
import com.onlinejudge.notification.config.SseProperties;
import com.onlinejudge.notification.service.ContestTimingCache;
import com.onlinejudge.notification.service.StandingsBroadcaster;
import com.onlinejudge.notification.sse.EmitterHandle;
import com.onlinejudge.notification.sse.SseRegistry;
import com.onlinejudge.notification.sse.StreamTokenService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class StandingsStreamController {

    private final StreamTokenService tokens;
    private final ContestTimingCache timings;
    private final StandingsBroadcaster broadcaster;
    private final SseRegistry registry;
    private final SseProperties props;

    public StandingsStreamController(StreamTokenService tokens, ContestTimingCache timings,
                                     StandingsBroadcaster broadcaster, SseRegistry registry, SseProperties props) {
        this.tokens = tokens;
        this.timings = timings;
        this.broadcaster = broadcaster;
        this.registry = registry;
        this.props = props;
    }

    @GetMapping("/api/contests/{id}/standings/stream")
    public SseEmitter stream(@PathVariable UUID id, @RequestParam("token") String token) {
        UUID userId = tokens.consume(token);
        ContestTimingView timing = timings.get(id);
        EmitterHandle handle = new EmitterHandle(userId, EmitterHandle.Kind.STANDINGS, id, new SseEmitter(0L));
        handle.sendRetry(3000);
        registry.register(handle);
        try {
            // resume = fresh snapshot: standings are state, not a log
            broadcaster.refresh(handle, true);
        } catch (RuntimeException e) {
            registry.remove(handle);
            handle.complete();
            throw e;
        }
        if (Instant.now().isAfter(timing.endTime().plusSeconds(props.contestGraceSeconds()))) {
            handle.byeAndComplete("contest ended");
        }
        return handle.emitter;
    }
}
