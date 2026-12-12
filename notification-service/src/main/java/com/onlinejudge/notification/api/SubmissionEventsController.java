package com.onlinejudge.notification.api;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.exception.ForbiddenException;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.notification.client.SubmissionEventsClient;
import com.onlinejudge.notification.client.SubmissionEventsView;
import com.onlinejudge.notification.sse.EmitterHandle;
import com.onlinejudge.notification.sse.SseRegistry;
import com.onlinejudge.notification.sse.StreamTokenService;
import feign.FeignException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class SubmissionEventsController {

    private final StreamTokenService tokens;
    private final SubmissionEventsClient submissions;
    private final SseRegistry registry;

    public SubmissionEventsController(StreamTokenService tokens, SubmissionEventsClient submissions,
                                      SseRegistry registry) {
        this.tokens = tokens;
        this.submissions = submissions;
        this.registry = registry;
    }

    @GetMapping("/api/submissions/{id}/events")
    public SseEmitter events(@PathVariable UUID id,
                             @RequestParam("token") String token,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        // stream identity comes ONLY from the single-use token — headers/Bearer are spoofable here
        UUID userId = tokens.consume(token);
        SubmissionEventsView view = fetch(id);
        if (!view.userId().equals(userId)) {
            throw new ForbiddenException("not your submission");
        }
        int fromSeq = parseSeq(lastEventId);
        boolean alreadyFinal = SubmissionStatus.valueOf(view.status()).isFinal();
        EmitterHandle handle = new EmitterHandle(userId, EmitterHandle.Kind.SUBMISSION, id,
                new SseEmitter(alreadyFinal ? 10_000L : 600_000L));
        handle.sendRetry(3000);
        if (!alreadyFinal) {
            registry.register(handle);
        }
        for (SubmissionEventsView.EventView event : view.events()) {
            if (event.seq() > fromSeq) {
                handle.deliverStatus(toPayload(view.id(), event));
            }
        }
        if (alreadyFinal) {
            handle.complete();
        }
        return handle.emitter;
    }

    private Map<String, Object> toPayload(UUID submissionId, SubmissionEventsView.EventView event) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("submissionId", submissionId);
        payload.put("status", event.status());
        payload.put("seq", event.seq());
        if (event.detail() != null) {
            for (String field : new String[]{"executionTimeMs", "memoryUsedKb", "errorMessage"}) {
                if (event.detail().hasNonNull(field)) {
                    payload.put(field, event.detail().get(field));
                }
            }
        }
        return payload;
    }

    private SubmissionEventsView fetch(UUID id) {
        ApiResponse<SubmissionEventsView> response;
        try {
            response = submissions.events(id);
        } catch (FeignException.NotFound e) {
            throw new NotFoundException("submission not found");
        } catch (FeignException e) {
            throw new ServiceUnavailableException("submission-service unavailable");
        }
        if (response == null || response.getData() == null) {
            throw new ServiceUnavailableException("submission-service unavailable");
        }
        return response.getData();
    }

    static int parseSeq(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(lastEventId.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
