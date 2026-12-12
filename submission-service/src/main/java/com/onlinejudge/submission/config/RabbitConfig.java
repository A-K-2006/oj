package com.onlinejudge.submission.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.messaging.RabbitNames;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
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
    public DirectExchange executionExchange() {
        return new DirectExchange(RabbitNames.EXECUTION_EXCHANGE, true, false);
    }

    @Bean
    public Queue executionQueue() {
        return QueueBuilder.durable(RabbitNames.EXECUTION_QUEUE)
                .withArguments(RabbitNames.executionQueueArgs())
                .build();
    }

    @Bean
    public Queue executionDlq() {
        return QueueBuilder.durable(RabbitNames.EXECUTION_DLQ).build();
    }

    @Bean
    public Binding executionBinding() {
        return BindingBuilder.bind(executionQueue()).to(executionExchange()).with(RabbitNames.RK_EXECUTION_JOB);
    }

    @Bean
    public TopicExchange resultsExchange() {
        return new TopicExchange(RabbitNames.RESULTS_EXCHANGE, true, false);
    }

    @Bean
    public Queue resultsQueue() {
        return QueueBuilder.durable(RabbitNames.RESULTS_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", RabbitNames.RESULTS_DLQ)
                .build();
    }

    @Bean
    public Queue resultsDlq() {
        return QueueBuilder.durable(RabbitNames.RESULTS_DLQ).build();
    }

    @Bean
    public Binding resultsBinding() {
        return BindingBuilder.bind(resultsQueue()).to(resultsExchange()).with(RabbitNames.RK_VERDICT_PATTERN);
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

    @Bean
    public DirectExchange notificationsExchange() {
        return new DirectExchange(RabbitNames.NOTIFICATIONS_EXCHANGE, true, false);
    }

    @Bean
    public Queue notificationsQueue() {
        return QueueBuilder.durable(RabbitNames.NOTIFICATIONS_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", RabbitNames.NOTIFICATIONS_DLQ)
                .build();
    }

    @Bean
    public Queue notificationsDlq() {
        return QueueBuilder.durable(RabbitNames.NOTIFICATIONS_DLQ).build();
    }

    @Bean
    public Binding notificationsBinding() {
        return BindingBuilder.bind(notificationsQueue()).to(notificationsExchange()).with(RabbitNames.RK_NOTIFICATION);
    }
}
