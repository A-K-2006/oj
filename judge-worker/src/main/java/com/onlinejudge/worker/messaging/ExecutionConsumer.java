package com.onlinejudge.worker.messaging;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.SubmissionStatusResponse;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.messaging.VerdictResult;
import com.onlinejudge.worker.client.SubmissionClient;
import com.onlinejudge.worker.config.SandboxProperties;
import com.onlinejudge.worker.service.InfraException;
import com.onlinejudge.worker.service.JudgeService;
import com.onlinejudge.worker.service.VerdictPublisher;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Component
public class ExecutionConsumer {

    private static final Logger log = LoggerFactory.getLogger(ExecutionConsumer.class);

    private final JudgeService judgeService;
    private final VerdictPublisher publisher;
    private final SubmissionClient submissionClient;
    private final RabbitTemplate rabbit;
    private final SandboxProperties props;
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public ExecutionConsumer(JudgeService judgeService, VerdictPublisher publisher,
                             SubmissionClient submissionClient, RabbitTemplate rabbit,
                             SandboxProperties props) {
        this.judgeService = judgeService;
        this.publisher = publisher;
        this.submissionClient = submissionClient;
        this.rabbit = rabbit;
        this.props = props;
    }

    @RabbitListener(queues = RabbitNames.EXECUTION_QUEUE, containerFactory = "workerListenerFactory")
    public void onJob(ExecutionJob job, Channel channel,
                      @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        if (!inFlight.add(job.jobId())) {
            log.warn("duplicate delivery of in-flight job {}, skipping", job.jobId());
            channel.basicAck(deliveryTag, false);
            return;
        }
        org.slf4j.MDC.put("traceId", job.traceId());
        try {
            if (alreadyFinal(job.submissionId())) {
                log.info("submission {} already final, skipping job {}", job.submissionId(), job.jobId());
                channel.basicAck(deliveryTag, false);
                return;
            }
            publisher.running(job);
            VerdictResult result = judgeService.judge(job);
            log.info("judged submission {} verdict {}", job.submissionId(), result.status());
            publisher.publish(job, result);
            channel.basicAck(deliveryTag, false);
        } catch (InfraException | com.github.dockerjava.api.exception.DockerException e) {
            log.error("infra failure judging {} (attempt {}): {}", job.submissionId(), job.attempt(), e.getMessage());
            retryOrPark(job, channel, deliveryTag, e.getMessage());
        } catch (Exception e) {
            log.error("unexpected failure judging {}", job.submissionId(), e);
            publisher.systemError(job, "unexpected worker failure");
            channel.basicNack(deliveryTag, false, false);
        } finally {
            inFlight.remove(job.jobId());
            org.slf4j.MDC.remove("traceId");
        }
    }

    private void retryOrPark(ExecutionJob job, Channel channel, long deliveryTag, String reason) throws IOException {
        if (job.attempt() < props.maxAttempts()) {
            try {
                Thread.sleep(1000L * job.attempt());
                ExecutionJob retry = new ExecutionJob(job.jobId(), job.submissionId(), job.userId(),
                        job.problemId(), job.contestId(), job.language(), job.code(), job.testSetId(),
                        job.storagePrefix(), job.timeLimitMs(), job.memoryLimitKb(), job.priority(),
                        job.attempt() + 1, job.traceId(), job.enqueuedAt());
                rabbit.convertAndSend(RabbitNames.EXECUTION_EXCHANGE, RabbitNames.RK_EXECUTION_JOB, retry,
                        message -> {
                            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
                            message.getMessageProperties().setPriority(job.priority());
                            return message;
                        });
                channel.basicAck(deliveryTag, false);
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.error("retry republish failed for {}", job.submissionId(), e);
            }
        }
        publisher.systemError(job, "infra failure after " + job.attempt() + " attempts: " + reason);
        channel.basicNack(deliveryTag, false, false);
    }

    private boolean alreadyFinal(UUID submissionId) {
        try {
            ApiResponse<SubmissionStatusResponse> response = submissionClient.status(submissionId);
            if (response != null && response.getData() != null) {
                return SubmissionStatus.valueOf(response.getData().status()).isFinal();
            }
        } catch (Exception e) {
            log.debug("already-final check failed for {}, proceeding: {}", submissionId, e.getMessage());
        }
        return false;
    }
}
