package com.onlinejudge.submission.service;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.submission.domain.SubmissionEvent;
import com.onlinejudge.submission.repo.SubmissionEventRepository;
import org.springframework.stereotype.Component;

@Component
public class EventLog {

    private final SubmissionEventRepository events;
    private final ObjectMapper mapper;

    public EventLog(SubmissionEventRepository events, ObjectMapper mapper) {
        this.events = events;
        this.mapper = mapper;
    }

    public int append(UUID submissionId, SubmissionStatus status, Map<String, Object> detail) {
        SubmissionEvent event = new SubmissionEvent();
        event.setSubmissionId(submissionId);
        event.setSeq(events.maxSeq(submissionId) + 1);
        event.setStatus(status);
        if (detail != null && !detail.isEmpty()) {
            event.setDetail(toJson(detail));
        }
        events.save(event);
        return event.getSeq();
    }

    private String toJson(Map<String, Object> detail) {
        try {
            return mapper.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("event detail not serializable", e);
        }
    }
}
