package com.onlinejudge.worker.service;

import java.time.Instant;
import java.util.List;

import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.messaging.VerdictResult;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class VerdictPublisher {

    private final RabbitTemplate rabbit;
    private final JudgeService judgeService;

    public VerdictPublisher(RabbitTemplate rabbit, JudgeService judgeService) {
        this.rabbit = rabbit;
        this.judgeService = judgeService;
    }

    public void running(ExecutionJob job) {
        publish(job, new VerdictResult(job.jobId(), job.submissionId(), SubmissionStatus.RUNNING,
                null, null, null, null, List.of(), judgeService.workerId(), job.attempt(),
                job.traceId(), Instant.now()));
    }

    public void systemError(ExecutionJob job, String message) {
        publish(job, new VerdictResult(job.jobId(), job.submissionId(), SubmissionStatus.SYSTEM_ERROR,
                null, null, null, message, List.of(), judgeService.workerId(), job.attempt(),
                job.traceId(), Instant.now()));
    }

    public void publish(ExecutionJob job, VerdictResult result) {
        String routingKey = job.contestId() == null
                ? RabbitNames.RK_VERDICT_PRACTICE
                : RabbitNames.RK_VERDICT_CONTEST;
        rabbit.convertAndSend(RabbitNames.RESULTS_EXCHANGE, routingKey, result, message -> {
            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            return message;
        });
    }
}
