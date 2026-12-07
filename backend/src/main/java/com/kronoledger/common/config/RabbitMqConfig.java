package com.kronoledger.common.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.rabbitmq.autoconfigure.RabbitTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Declares the RabbitMQ topology: event exchange, TTL retry queues, and dead-letter queue. */
@Configuration
public class RabbitMqConfig {

    private static final Logger log = LoggerFactory.getLogger(RabbitMqConfig.class);

    public static final String EVENTS_EXCHANGE = "krono.events.exchange";
    public static final String RETRY_EXCHANGE = "krono.webhooks.retry.exchange";
    public static final String DLX_EXCHANGE = "krono.webhooks.dlx";

    public static final String WEBHOOK_DELIVER_QUEUE = "krono.webhooks.deliver";
    public static final String WEBHOOK_RETRY_1_QUEUE = "krono.webhooks.retry.1";
    public static final String WEBHOOK_RETRY_2_QUEUE = "krono.webhooks.retry.2";
    public static final String WEBHOOK_RETRY_3_QUEUE = "krono.webhooks.retry.3";
    public static final String WEBHOOK_RETRY_4_QUEUE = "krono.webhooks.retry.4";
    public static final String WEBHOOK_DLQ = "krono.webhooks.dlq";

    public static final String DELIVER_ROUTING_KEY = "deliver";
    public static final String DLQ_ROUTING_KEY = "dlq";

    /** Enables mandatory routing and broker confirm/return callbacks on the auto-configured template. */
    @Bean
    RabbitTemplateCustomizer publisherConfirmCustomizer() {
        return (RabbitTemplate template) -> {
            template.setMandatory(true);
            template.setConfirmCallback((CorrelationData correlationData, boolean ack, String cause) -> {
                if (!ack) {
                    log.warn(
                            "RabbitMQ broker NACK: correlationId={}, cause={}",
                            correlationData == null ? "unknown" : correlationData.getId(),
                            cause
                    );
                }
            });
            template.setReturnsCallback(returned -> log.warn(
                    "Unroutable AMQP message returned: exchange={}, routingKey={}, replyText={}",
                    returned.getExchange(),
                    returned.getRoutingKey(),
                    returned.getReplyText()
            ));
        };
    }

    @Bean
    TopicExchange eventsExchange() {
        return new TopicExchange(EVENTS_EXCHANGE, true, false);
    }

    @Bean
    DirectExchange retryExchange() {
        return new DirectExchange(RETRY_EXCHANGE, true, false);
    }

    @Bean
    DirectExchange dlxExchange() {
        return new DirectExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    Queue webhookDeliverQueue() {
        return QueueBuilder.durable(WEBHOOK_DELIVER_QUEUE).build();
    }

    @Bean
    Queue webhookRetry1Queue(@Value("${krono.webhooks.retry.delay1-ms:5000}") int ttlMs) {
        return buildRetryQueue(WEBHOOK_RETRY_1_QUEUE, ttlMs);
    }

    @Bean
    Queue webhookRetry2Queue(@Value("${krono.webhooks.retry.delay2-ms:30000}") int ttlMs) {
        return buildRetryQueue(WEBHOOK_RETRY_2_QUEUE, ttlMs);
    }

    @Bean
    Queue webhookRetry3Queue(@Value("${krono.webhooks.retry.delay3-ms:120000}") int ttlMs) {
        return buildRetryQueue(WEBHOOK_RETRY_3_QUEUE, ttlMs);
    }

    @Bean
    Queue webhookRetry4Queue(@Value("${krono.webhooks.retry.delay4-ms:600000}") int ttlMs) {
        return buildRetryQueue(WEBHOOK_RETRY_4_QUEUE, ttlMs);
    }

    @Bean
    Queue webhookDlq() {
        return QueueBuilder.durable(WEBHOOK_DLQ).build();
    }

    @Bean
    Binding bindEventsToDeliver(Queue webhookDeliverQueue, TopicExchange eventsExchange) {
        return BindingBuilder.bind(webhookDeliverQueue).to(eventsExchange).with("transfer.#");
    }

    @Bean
    Binding bindRetryReturnToDeliver(Queue webhookDeliverQueue, DirectExchange retryExchange) {
        return BindingBuilder.bind(webhookDeliverQueue).to(retryExchange).with(DELIVER_ROUTING_KEY);
    }

    @Bean
    Binding bindRetry1(Queue webhookRetry1Queue, DirectExchange retryExchange) {
        return BindingBuilder.bind(webhookRetry1Queue).to(retryExchange).with("retry.1");
    }

    @Bean
    Binding bindRetry2(Queue webhookRetry2Queue, DirectExchange retryExchange) {
        return BindingBuilder.bind(webhookRetry2Queue).to(retryExchange).with("retry.2");
    }

    @Bean
    Binding bindRetry3(Queue webhookRetry3Queue, DirectExchange retryExchange) {
        return BindingBuilder.bind(webhookRetry3Queue).to(retryExchange).with("retry.3");
    }

    @Bean
    Binding bindRetry4(Queue webhookRetry4Queue, DirectExchange retryExchange) {
        return BindingBuilder.bind(webhookRetry4Queue).to(retryExchange).with("retry.4");
    }

    @Bean
    Binding bindDlq(Queue webhookDlq, DirectExchange dlxExchange) {
        return BindingBuilder.bind(webhookDlq).to(dlxExchange).with(DLQ_ROUTING_KEY);
    }

    private static Queue buildRetryQueue(String name, int ttlMs) {
        return QueueBuilder.durable(name)
                .withArgument("x-message-ttl", ttlMs)
                .withArgument("x-dead-letter-exchange", RETRY_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", DELIVER_ROUTING_KEY)
                .build();
    }
}
