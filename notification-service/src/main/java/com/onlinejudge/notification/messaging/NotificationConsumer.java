package com.onlinejudge.notification.messaging;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.messaging.NotificationEvent;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.notification.domain.Notification;
import com.onlinejudge.notification.service.NotificationStore;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Component
public class NotificationConsumer {

    private static final Logger log = LoggerFactory.getLogger(NotificationConsumer.class);

    private final ObjectMapper mapper;
    private final NotificationStore store;
    private final StringRedisTemplate redis;

    public NotificationConsumer(ObjectMapper mapper, NotificationStore store, StringRedisTemplate redis) {
        this.mapper = mapper;
        this.store = store;
        this.redis = redis;
    }

    // exclusive: exactly one instance consumes (auto-failover), so per-user seq stays
    // ordered; the other instances still receive everything via Redis fan-out
    @RabbitListener(queues = RabbitNames.NOTIFICATIONS_QUEUE, exclusive = true)
    public void onNotification(Message message, Channel channel,
                               @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        try {
            // raw Message: the outbox poller publishes payloads as generic Maps, so the
            // wire __TypeId__ is LinkedHashMap — a typed listener parameter would fail
            NotificationEvent event = mapper.readValue(message.getBody(), NotificationEvent.class);
            org.slf4j.MDC.put("traceId", event.traceId());
            if ("VERDICT_READY".equals(event.type())) {
                Notification saved = store.persist(event);
                if (saved != null) {
                    log.info("notification {} stored for user {}", saved.getId(), event.userId());
                    publishSubmission(event);
                    publishUser(event, saved);
                }
            } else if ("STATUS_UPDATE".equals(event.type())) {
                publishSubmission(event);
            }
            channel.basicAck(deliveryTag, false);
        } catch (Exception e) {
            log.error("notification processing failed, parking in DLQ", e);
            channel.basicNack(deliveryTag, false, false);
        } finally {
            org.slf4j.MDC.remove("traceId");
        }
    }

    private void publishSubmission(NotificationEvent event) throws Exception {
        Object submissionId = event.payload().get("submissionId");
        redis.convertAndSend("sse:submission:" + submissionId, mapper.writeValueAsString(event.payload()));
    }

    private void publishUser(NotificationEvent event, Notification saved) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("id", saved.getId().toString());
        payload.put("seq", saved.getSeq());
        payload.put("type", saved.getType());
        payload.put("payload", event.payload());
        payload.put("occurredAt", event.occurredAt());
        redis.convertAndSend("sse:user:" + event.userId(), mapper.writeValueAsString(payload));
    }
}
