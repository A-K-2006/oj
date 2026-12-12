package com.onlinejudge.notification.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.messaging.NotificationEvent;
import com.onlinejudge.notification.domain.Notification;
import com.onlinejudge.notification.repo.NotificationRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class NotificationStore {

    private final NotificationRepository notifications;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    public NotificationStore(NotificationRepository notifications, TransactionTemplate tx, ObjectMapper mapper) {
        this.notifications = notifications;
        this.tx = tx;
        this.mapper = mapper;
    }

    public Notification persist(NotificationEvent event) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return tx.execute(status -> {
                    if (notifications.existsById(event.eventId())) {
                        return null;
                    }
                    Notification n = new Notification();
                    n.setId(event.eventId());
                    n.setUserId(event.userId());
                    n.setSeq(notifications.maxSeq(event.userId()) + 1);
                    n.setType(event.type());
                    n.setPayload(toJson(event));
                    return notifications.saveAndFlush(n);
                });
            } catch (DataIntegrityViolationException race) {
                if (notifications.existsById(event.eventId())) {
                    return null;
                }
                // seq collision: fresh tx re-reads maxSeq on the next attempt
            }
        }
        throw new IllegalStateException("notification seq conflict after 3 attempts: " + event.eventId());
    }

    private String toJson(NotificationEvent event) {
        try {
            return mapper.writeValueAsString(event.payload());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("notification payload not serializable", e);
        }
    }
}
