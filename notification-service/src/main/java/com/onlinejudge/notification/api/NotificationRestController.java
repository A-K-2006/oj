package com.onlinejudge.notification.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.security.AuthContextHolder;
import com.onlinejudge.notification.domain.Notification;
import com.onlinejudge.notification.repo.NotificationRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/users/me/notifications")
public class NotificationRestController {

    private final NotificationRepository notifications;
    private final ObjectMapper mapper;

    public NotificationRestController(NotificationRepository notifications, ObjectMapper mapper) {
        this.notifications = notifications;
        this.mapper = mapper;
    }

    @GetMapping
    public ApiResponse<NotificationPage> list(@RequestParam(defaultValue = "0") int afterSeq,
                                              @RequestParam(defaultValue = "50") int limit) {
        UUID userId = AuthContextHolder.require().userId();
        afterSeq = Math.max(0, afterSeq);
        limit = Math.min(Math.max(1, limit), 200);
        Page<Notification> page = notifications.findByUserIdAndSeqGreaterThanOrderBySeq(
                userId, afterSeq, PageRequest.of(0, limit));
        List<NotificationView> views = page.getContent().stream().map(this::toView).toList();
        int nextSeq = views.isEmpty() ? afterSeq : views.get(views.size() - 1).seq();
        return ApiResponse.ok(new NotificationPage(views, page.getTotalElements(), nextSeq));
    }

    @PostMapping("/{id}/read")
    public ApiResponse<Void> markRead(@PathVariable UUID id) {
        UUID userId = AuthContextHolder.require().userId();
        Notification notification = notifications.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new NotFoundException("notification not found"));
        notification.setReadAt(Instant.now());
        notifications.save(notification);
        return ApiResponse.ok();
    }

    private NotificationView toView(Notification notification) {
        try {
            JsonNode payload = mapper.readTree(notification.getPayload());
            return new NotificationView(notification.getId(), notification.getSeq(), notification.getType(),
                    payload, notification.getCreatedAt(), notification.getReadAt());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("notification payload not valid JSON", e);
        }
    }

    public record NotificationView(UUID id, int seq, String type, JsonNode payload, Instant occurredAt, Instant readAt) {
    }

    public record NotificationPage(List<NotificationView> notifications, long total, int nextSeq) {
    }
}
