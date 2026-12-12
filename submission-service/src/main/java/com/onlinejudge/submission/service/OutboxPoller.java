package com.onlinejudge.submission.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.submission.domain.OutboxEntry;
import com.onlinejudge.submission.repo.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class OutboxPoller {

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);

    private final OutboxRepository outbox;
    private final RabbitTemplate rabbit;
    private final ObjectMapper mapper;
    private final VerdictService verdicts;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final int batchSize;
    private final long confirmTimeoutMs;

    public OutboxPoller(OutboxRepository outbox, RabbitTemplate rabbit, ObjectMapper mapper,
                        VerdictService verdicts, TransactionTemplate tx,
                        @Value("${judge.outbox.enabled:true}") boolean enabled,
                        @Value("${judge.outbox.batch-size:50}") int batchSize,
                        @Value("${judge.outbox.confirm-timeout-ms:5000}") long confirmTimeoutMs) {
        this.outbox = outbox;
        this.rabbit = rabbit;
        this.mapper = mapper;
        this.verdicts = verdicts;
        this.tx = tx;
        this.enabled = enabled;
        this.batchSize = batchSize;
        this.confirmTimeoutMs = confirmTimeoutMs;
    }

    @Scheduled(fixedDelayString = "${judge.outbox.poll-ms:250}")
    public void poll() {
        if (enabled) {
            pollOnce();
        }
    }

    public void pollOnce() {
        tx.executeWithoutResult(status -> {
            List<OutboxEntry> batch = outbox.claimBatch(batchSize);
            for (OutboxEntry entry : batch) {
                try {
                    if (!publish(entry)) {
                        break;
                    }
                } catch (Exception e) {
                    // broker unreachable or confirm timeout: leave the row unpublished,
                    // keep marks for entries already confirmed, retry next tick
                    log.warn("outbox publish failed for {}, will retry: {}", entry.getId(), e.getMessage());
                    break;
                }
            }
        });
    }

    private boolean publish(OutboxEntry entry) throws Exception {
        String exchange = exchangeFor(entry.getAggregateType());
        if (exchange == null) {
            log.error("unknown outbox aggregate type {}, parking entry", entry.getAggregateType());
            reject(entry, "unknown aggregate type");
            return true;
        }
        Object payload = mapper.readValue(entry.getPayload(), Object.class);
        CorrelationData correlation = new CorrelationData(entry.getId().toString());
        rabbit.convertAndSend(exchange, entry.getRoutingKey(), payload, message -> {
            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            if (payload instanceof Map<?, ?> map && map.get("priority") instanceof Number priority) {
                message.getMessageProperties().setPriority(priority.intValue());
            }
            return message;
        }, correlation);

        CorrelationData.Confirm confirm = correlation.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
        if (confirm != null && confirm.isAck() && correlation.getReturned() == null) {
            entry.setPublishedAt(Instant.now());
            return true;
        }
        String reason = confirm != null && !confirm.isAck()
                ? "publisher confirm nack (queue full or broker rejection)"
                : "message returned (unroutable)";
        reject(entry, reason);
        return true;
    }

    private void reject(OutboxEntry entry, String reason) {
        log.warn("outbox entry {} rejected: {}", entry.getId(), reason);
        entry.setPublishedAt(Instant.now());
        if (OutboxWriter.EXECUTION_JOB.equals(entry.getAggregateType())) {
            try {
                UUID submissionId = UUID.fromString(mapper.readTree(entry.getPayload()).get("submissionId").asText());
                verdicts.markRejected(submissionId, "publish rejected: " + reason);
            } catch (Exception e) {
                log.error("cannot mark submission REJECTED for outbox entry {}", entry.getId(), e);
            }
        }
    }

    private String exchangeFor(String aggregateType) {
        return switch (aggregateType) {
            case OutboxWriter.EXECUTION_JOB -> RabbitNames.EXECUTION_EXCHANGE;
            case OutboxWriter.NOTIFICATION -> RabbitNames.NOTIFICATIONS_EXCHANGE;
            case OutboxWriter.LEADERBOARD_UPDATE -> RabbitNames.RESULTS_EXCHANGE;
            default -> null;
        };
    }
}
