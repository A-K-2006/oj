package com.onlinejudge.submission.api;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.SubmissionStatusResponse;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.submission.api.dto.SubmissionEventsResponse;
import com.onlinejudge.submission.domain.Submission;
import com.onlinejudge.submission.domain.SubmissionEvent;
import com.onlinejudge.submission.repo.SubmissionEventRepository;
import com.onlinejudge.submission.repo.SubmissionRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/submissions")
public class InternalSubmissionController {

    private final SubmissionRepository submissions;
    private final SubmissionEventRepository events;
    private final ObjectMapper mapper;

    public InternalSubmissionController(SubmissionRepository submissions, SubmissionEventRepository events,
                                        ObjectMapper mapper) {
        this.submissions = submissions;
        this.events = events;
        this.mapper = mapper;
    }

    @GetMapping("/{id}")
    public ApiResponse<SubmissionStatusResponse> status(@PathVariable UUID id) {
        return ApiResponse.ok(submissions.findById(id)
                .map(s -> new SubmissionStatusResponse(s.getId(), s.getStatus().name()))
                .orElseThrow(() -> new NotFoundException("submission not found")));
    }

    @GetMapping("/{id}/events")
    public ApiResponse<SubmissionEventsResponse> events(@PathVariable UUID id) {
        Submission submission = submissions.findById(id)
                .orElseThrow(() -> new NotFoundException("submission not found"));
        List<SubmissionEventsResponse.EventView> views = events.findBySubmissionIdOrderBySeq(id).stream()
                .map(e -> new SubmissionEventsResponse.EventView(e.getSeq(), e.getStatus().name(),
                        parseDetail(e), e.getCreatedAt()))
                .toList();
        return ApiResponse.ok(new SubmissionEventsResponse(submission.getId(), submission.getUserId(),
                submission.getContestId(), submission.getStatus().name(), views));
    }

    private JsonNode parseDetail(SubmissionEvent event) {
        if (event.getDetail() == null) {
            return mapper.nullNode();
        }
        try {
            return mapper.readTree(event.getDetail());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("event detail not valid JSON", e);
        }
    }
}
