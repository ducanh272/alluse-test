package com.example.order.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/** Spring Boot's KafkaAdmin creates these topics at startup if they don't exist yet. */
@Configuration(proxyBeanMethods = false)
public class KafkaTopicConfig {

    public static final String ORDER_EVENTS = "order-events";
    public static final String ORDER_EVENTS_DLT = "order-events.DLT";

    @Bean
    NewTopic orderEventsTopic() {
        return TopicBuilder.name(ORDER_EVENTS).partitions(3).replicas(1).build();
    }

    // Same partition count as the main topic: the dead-letter recoverer sends a failed record to
    // the same partition number it came from by default.
    @Bean
    NewTopic orderEventsDltTopic() {
        return TopicBuilder.name(ORDER_EVENTS_DLT).partitions(3).replicas(1).build();
    }
}
