package com.onlinejudge.leaderboard.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.messaging.RabbitNames;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitConfig {

    @Bean
    public MessageConverter jsonMessageConverter(ObjectMapper mapper) {
        return new Jackson2JsonMessageConverter(mapper);
    }

    @Bean
    public TopicExchange resultsExchange() {
        return new TopicExchange(RabbitNames.RESULTS_EXCHANGE, true, false);
    }

    @Bean
    public Queue leaderboardQueue() {
        return QueueBuilder.durable(RabbitNames.LEADERBOARD_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", RabbitNames.LEADERBOARD_DLQ)
                .build();
    }

    @Bean
    public Queue leaderboardDlq() {
        return QueueBuilder.durable(RabbitNames.LEADERBOARD_DLQ).build();
    }

    @Bean
    public Binding leaderboardBinding() {
        return BindingBuilder.bind(leaderboardQueue()).to(resultsExchange()).with(RabbitNames.RK_LEADERBOARD_UPDATE);
    }
}
