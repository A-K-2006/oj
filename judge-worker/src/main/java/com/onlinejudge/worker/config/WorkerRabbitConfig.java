package com.onlinejudge.worker.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.messaging.RabbitNames;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerRabbitConfig {

    @Bean
    public MessageConverter jsonMessageConverter(ObjectMapper mapper) {
        return new Jackson2JsonMessageConverter(mapper);
    }

    // Identical declarations to submission-service (shared args in RabbitNames);
    // whichever service starts first creates them, the other redeclares idempotently.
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
    public SimpleRabbitListenerContainerFactory workerListenerFactory(
            ConnectionFactory connectionFactory,
            SimpleRabbitListenerContainerFactoryConfigurer configurer,
            MessageConverter converter) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setMessageConverter(converter);
        factory.setPrefetchCount(1);
        factory.setConcurrentConsumers(1);
        factory.setMaxConcurrentConsumers(1);
        return factory;
    }
}
