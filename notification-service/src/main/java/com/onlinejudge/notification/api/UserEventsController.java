package com.onlinejudge.notification.api;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.notification.domain.Notification;
import com.onlinejudge.notification.repo.NotificationRepository;
import com.onlinejudge.notification.sse.EmitterHandle;
import com.onlinejudge.notification.sse.SseRegistry;
import com.onlinejudge.notification.sse.StreamTokenService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class UserEventsController {

    private final StreamTokenService tokens;
    private final NotificationRepository notifications;
    private final SseRegistry registry;
    private final ObjectMapper mapper;

    public UserEventsController(StreamTokenService tokens, NotificationRepository notifications,
                                SseRegistry registry, ObjectMapper mapper) {
        this.tokens = tokens;
        this.notifications = notifications;
        this.registry = registry;
        this.mapper = mapper;
    }

    @GetMapping("/api/users/me/events")
    public SseEmitter events(@RequestParam("token") String token,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        UUID userId = tokens.consume(token);
        EmitterHandle handle = new EmitterHandle(userId, EmitterHandle.Kind.USER, userId, new SseEmitter(0L));
        handle.sendRetry(3000);
        registry.register(handle);
        int fromSeq = SubmissionEventsController.parseSeq(lastEventId);
        for (Notification notification : notifications.findByUserIdAndSeqGreaterThanOrderBySeq(userId, fromSeq)) {
            handle.deliverNotification(toPayload(notification));
        }
        return handle.emitter;
    }

    private Map<String, Object> toPayload(Notification notification) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("id", notification.getId().toString());
        payload.put("seq", notification.getSeq());
        payload.put("type", notification.getType());
        payload.put("occurredAt", notification.getCreatedAt());
        try {
            payload.put("payload", mapper.readValue(notification.getPayload(), Map.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("notification payload not valid JSON", e);
        }
        return payload;
    }
}
