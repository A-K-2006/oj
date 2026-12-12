package com.onlinejudge.submission.messaging;

import java.io.IOException;

import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.messaging.VerdictResult;
import com.onlinejudge.submission.service.VerdictService;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Component
public class ResultConsumer {

    private static final Logger log = LoggerFactory.getLogger(ResultConsumer.class);

    private final VerdictService verdicts;

    public ResultConsumer(VerdictService verdicts) {
        this.verdicts = verdicts;
    }

    @RabbitListener(queues = RabbitNames.RESULTS_QUEUE)
    public void onVerdict(VerdictResult verdict, Channel channel,
                          @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        org.slf4j.MDC.put("traceId", verdict.traceId());
        try {
            verdicts.apply(verdict);
            channel.basicAck(deliveryTag, false);
        } catch (Exception e) {
            log.error("verdict processing failed for {}, parking in DLQ", verdict.submissionId(), e);
            channel.basicNack(deliveryTag, false, false);
        } finally {
            org.slf4j.MDC.remove("traceId");
        }
    }
}
