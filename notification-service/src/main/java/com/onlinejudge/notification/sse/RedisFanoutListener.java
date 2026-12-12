package com.onlinejudge.notification.sse;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.notification.service.StandingsBroadcaster;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

@Component
public class RedisFanoutListener implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisFanoutListener.class);

    private final ObjectMapper mapper;
    private final SseRegistry registry;
    private final StandingsBroadcaster broadcaster;
    // blocking Feign fetches must never run on the Redis subscriber thread
    private final ExecutorService standingsExecutor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "standings-fetch");
        thread.setDaemon(true);
        return thread;
    });

    public RedisFanoutListener(ObjectMapper mapper, SseRegistry registry, StandingsBroadcaster broadcaster) {
        this.mapper = mapper;
        this.registry = registry;
        this.broadcaster = broadcaster;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        try {
            if (channel.startsWith("sse:submission:")) {
                UUID submissionId = UUID.fromString(channel.substring("sse:submission:".length()));
                Map<String, Object> payload = mapper.readValue(message.getBody(), new TypeReference<>() {
                });
                for (EmitterHandle handle : registry.forTarget(EmitterHandle.Kind.SUBMISSION, submissionId)) {
                    handle.deliverStatus(payload);
                }
            } else if (channel.startsWith("sse:user:")) {
                UUID userId = UUID.fromString(channel.substring("sse:user:".length()));
                Map<String, Object> payload = mapper.readValue(message.getBody(), new TypeReference<>() {
                });
                for (EmitterHandle handle : registry.forTarget(EmitterHandle.Kind.USER, userId)) {
                    handle.deliverNotification(payload);
                }
            } else if (channel.startsWith("sse:contest:")) {
                UUID contestId = UUID.fromString(channel.substring("sse:contest:".length()));
                standingsExecutor.submit(() -> {
                    try {
                        broadcaster.broadcast(contestId);
                    } catch (Exception e) {
                        log.warn("standings broadcast failed for contest {}", contestId, e);
                    }
                });
            }
        } catch (Exception e) {
            log.warn("fan-out delivery failed on channel {}", channel, e);
        }
    }

    @PreDestroy
    void shutdown() {
        standingsExecutor.shutdownNow();
    }
}
