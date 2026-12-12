package com.onlinejudge.leaderboard.messaging;

import java.io.IOException;

import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.service.ContestTimingCache;
import com.onlinejudge.leaderboard.service.RedisStandingsStore;
import com.onlinejudge.leaderboard.service.StandingsService;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

@Component
public class LeaderboardUpdateListener {

    private static final Logger log = LoggerFactory.getLogger(LeaderboardUpdateListener.class);

    private final ContestTimingCache timings;
    private final StandingsService standings;
    private final RedisStandingsStore redis;

    public LeaderboardUpdateListener(ContestTimingCache timings, StandingsService standings,
                                     RedisStandingsStore redis) {
        this.timings = timings;
        this.standings = standings;
        this.redis = redis;
    }

    @RabbitListener(queues = RabbitNames.LEADERBOARD_QUEUE)
    public void onUpdate(LeaderboardUpdate event, Channel channel,
                         @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        org.slf4j.MDC.put("traceId", event.traceId());
        try {
            ContestTiming timing = timings.get(event.contestId());
            Standing updated = standings.handle(event, timing);
            if (updated != null) {
                redis.applyUpdate(updated, timing);
            }
            channel.basicAck(deliveryTag, false);
        } catch (Exception e) {
            log.error("leaderboard update {} failed, parking in DLQ", event.eventId(), e);
            channel.basicNack(deliveryTag, false, false);
        } finally {
            org.slf4j.MDC.remove("traceId");
        }
    }
}
