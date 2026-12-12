package com.onlinejudge.notification.sse;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.onlinejudge.common.domain.SubmissionStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

public class EmitterHandle {

    public enum Kind { SUBMISSION, USER, STANDINGS }

    public final UUID userId;
    public final Kind kind;
    public final UUID targetId;
    public final SseEmitter emitter;
    public final Object lock = new Object();

    public volatile boolean closed;
    int lastSentSeq;
    public volatile long lastVersion = -1;
    public volatile Boolean lastFrozen;
    Runnable onDead = () -> {
    };
    private final Set<UUID> seenNotificationIds = ConcurrentHashMap.newKeySet();

    public EmitterHandle(UUID userId, Kind kind, UUID targetId, SseEmitter emitter) {
        this.userId = userId;
        this.kind = kind;
        this.targetId = targetId;
        this.emitter = emitter;
    }

    io.micrometer.core.instrument.Counter delivered;

    public boolean send(String event, Object data, String id) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            try {
                SseEmitter.SseEventBuilder builder = SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON);
                if (id != null) {
                    builder.id(id);
                }
                emitter.send(builder);
                if (delivered != null) {
                    delivered.increment();
                }
                return true;
            } catch (Exception e) {
                dead();
                return false;
            }
        }
    }

    public void sendRetry(long millis) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().reconnectTime(millis));
            } catch (Exception e) {
                dead();
            }
        }
    }

    public void comment(String text) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment(text));
            } catch (Exception e) {
                dead();
            }
        }
    }

    public void deliverStatus(Map<String, Object> payload) {
        int seq = ((Number) payload.get("seq")).intValue();
        synchronized (lock) {
            if (closed || seq <= lastSentSeq) {
                return;
            }
            boolean isFinal = SubmissionStatus.valueOf((String) payload.get("status")).isFinal();
            Map<String, Object> data = new HashMap<>(payload);
            if (isFinal) {
                data.put("final", true);
            }
            if (send(isFinal ? "verdict" : "status", data, String.valueOf(seq))) {
                lastSentSeq = seq;
                if (isFinal) {
                    complete();
                }
            }
        }
    }

    public void deliverNotification(Map<String, Object> payload) {
        UUID id = UUID.fromString(String.valueOf(payload.get("id")));
        synchronized (lock) {
            if (closed || !seenNotificationIds.add(id)) {
                return;
            }
            int seq = ((Number) payload.get("seq")).intValue();
            if (send("notification", payload, String.valueOf(seq))) {
                lastSentSeq = Math.max(lastSentSeq, seq);
            }
        }
    }

    public void complete() {
        synchronized (lock) {
            if (!closed) {
                closed = true;
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    // already completed or broken pipe
                }
            }
        }
    }

    public void byeAndComplete(String reason) {
        send("bye", Map.of("reason", reason), null);
        complete();
    }

    private void dead() {
        closed = true;
        onDead.run();
    }
}
