package com.onlinejudge.notification.sse;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.onlinejudge.notification.config.SseProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

@Component
public class SseRegistry {

    private final List<EmitterHandle> all = new CopyOnWriteArrayList<>();
    private final Map<UUID, LinkedHashSet<EmitterHandle>> byUser = new ConcurrentHashMap<>();
    private final AtomicInteger active = new AtomicInteger();
    private final SseProperties props;
    private final MeterRegistry meters;

    public SseRegistry(SseProperties props, MeterRegistry meters) {
        this.props = props;
        this.meters = meters;
        Gauge.builder("sse.emitters.active", active, AtomicInteger::get).register(meters);
    }

    public void register(EmitterHandle handle) {
        handle.delivered = io.micrometer.core.instrument.Counter.builder("sse.events.delivered")
                .tag("kind", handle.kind.name().toLowerCase()).register(meters);
        handle.onDead = () -> remove(handle);
        handle.emitter.onCompletion(() -> remove(handle));
        handle.emitter.onTimeout(() -> {
            remove(handle);
            handle.complete();
        });
        handle.emitter.onError(e -> remove(handle));
        all.add(handle);
        active.incrementAndGet();
        LinkedHashSet<EmitterHandle> set = byUser.computeIfAbsent(handle.userId, k -> new LinkedHashSet<>());
        List<EmitterHandle> evicted = new ArrayList<>();
        synchronized (set) {
            set.add(handle);
            while (set.size() > props.maxEmittersPerUser()) {
                Iterator<EmitterHandle> it = set.iterator();
                EmitterHandle oldest = it.next();
                it.remove();
                evicted.add(oldest);
            }
        }
        for (EmitterHandle oldest : evicted) {
            oldest.byeAndComplete("evicted: per-user connection cap");
        }
    }

    public void remove(EmitterHandle handle) {
        if (all.remove(handle)) {
            active.decrementAndGet();
        }
        LinkedHashSet<EmitterHandle> set = byUser.get(handle.userId);
        if (set != null) {
            synchronized (set) {
                set.remove(handle);
            }
        }
    }

    public List<EmitterHandle> snapshot() {
        return List.copyOf(all);
    }

    public List<EmitterHandle> forTarget(EmitterHandle.Kind kind, UUID targetId) {
        return all.stream().filter(h -> h.kind == kind && h.targetId.equals(targetId)).toList();
    }

    public int activeCount() {
        return active.get();
    }

    @PreDestroy
    void shutdown() {
        for (EmitterHandle handle : snapshot()) {
            handle.byeAndComplete("server shutdown");
        }
    }
}
