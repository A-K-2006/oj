package com.onlinejudge.submission.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.submission.domain.OutboxEntry;
import com.onlinejudge.submission.repo.OutboxRepository;
import org.springframework.stereotype.Component;

@Component
public class OutboxWriter {

    public static final String EXECUTION_JOB = "EXECUTION_JOB";
    public static final String NOTIFICATION = "NOTIFICATION";
    public static final String LEADERBOARD_UPDATE = "LEADERBOARD_UPDATE";

    private final OutboxRepository outbox;
    private final ObjectMapper mapper;

    public OutboxWriter(OutboxRepository outbox, ObjectMapper mapper) {
        this.outbox = outbox;
        this.mapper = mapper;
    }

    public void write(String aggregateType, String routingKey, Object payload) {
        OutboxEntry entry = new OutboxEntry();
        entry.setAggregateType(aggregateType);
        entry.setRoutingKey(routingKey);
        try {
            entry.setPayload(mapper.writeValueAsString(payload));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("outbox payload not serializable", e);
        }
        outbox.save(entry);
    }
}
