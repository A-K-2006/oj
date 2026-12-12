package com.onlinejudge.common.messaging;

import java.util.Map;

public final class RabbitNames {

    public static final String EXECUTION_EXCHANGE = "execution-exchange";
    public static final String EXECUTION_QUEUE = "execution-queue";
    public static final String EXECUTION_DLQ = "execution-dlq";
    public static final String RK_EXECUTION_JOB = "execution.job";

    public static final String RESULTS_EXCHANGE = "results-exchange";
    public static final String RESULTS_QUEUE = "results-queue";
    public static final String RESULTS_DLQ = "results-dlq";
    public static final String RK_VERDICT_CONTEST = "verdict.contest";
    public static final String RK_VERDICT_PRACTICE = "verdict.practice";
    public static final String RK_VERDICT_PATTERN = "verdict.*";
    public static final String RK_LEADERBOARD_UPDATE = "leaderboard.update";

    public static final String LEADERBOARD_QUEUE = "leaderboard-queue";
    public static final String LEADERBOARD_DLQ = "leaderboard-dlq";

    public static final String NOTIFICATIONS_EXCHANGE = "notifications-exchange";
    public static final String NOTIFICATIONS_QUEUE = "notifications-queue";
    public static final String NOTIFICATIONS_DLQ = "notifications-dlq";
    public static final String RK_NOTIFICATION = "notification";

    // Shared by every declarer (submission-service, judge-worker): identical args,
    // otherwise RabbitMQ rejects the redeclaration with PRECONDITION_FAILED.
    public static Map<String, Object> executionQueueArgs() {
        return Map.of(
                "x-max-priority", 10,
                "x-message-ttl", 600_000,
                "x-max-length", 10_000,
                "x-overflow", "reject-publish",
                "x-dead-letter-exchange", "",
                "x-dead-letter-routing-key", EXECUTION_DLQ);
    }

    private RabbitNames() {
    }
}
