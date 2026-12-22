package com.example.inventory.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.core.JacksonException;

@Configuration(proxyBeanMethods = false)
public class KafkaConsumerConfig {

    public static final String ORDER_EVENTS = "order-events";
    public static final String ORDER_EVENTS_DLT = "order-events.DLT";

    private static final Logger log = LoggerFactory.getLogger(KafkaConsumerConfig.class);

    /**
     * What happens when the listener throws. Spring Boot attaches this bean to the
     * {@code @KafkaListener} container automatically.
     *
     * <ul>
     *   <li>Other errors (for example the database being down) are retried in place 3 times,
     *       1 second apart. Retrying in place blocks the partition, so events stay in order.</li>
     *   <li>After the last retry the record goes to {@code order-events.DLT} and its offset is
     *       committed, so consumption moves on.</li>
     *   <li>Bad input can never succeed, so it goes to the DLT straight away: unparseable JSON
     *       ({@link JacksonException}) and invalid events ({@link IllegalArgumentException}).</li>
     * </ul>
     *
     * <p>The DLT topic is named explicitly: Spring Kafka 4's default would be
     * {@code order-events-dlt}. The record keeps its partition number, so the DLT needs at least
     * as many partitions as {@code order-events}.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafkaTemplate) {
        var deadLetterPublisher = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> new TopicPartition(ORDER_EVENTS_DLT, record.partition()));
        // The publisher itself logs nothing, so log each record sent to the DLT.
        ConsumerRecordRecoverer recoverer = (record, exception) -> {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(exception);
            log.warn("Sending {}-{} offset {} (key {}) to {}: {}", record.topic(), record.partition(),
                    record.offset(), record.key(), ORDER_EVENTS_DLT, cause.toString());
            deadLetterPublisher.accept(record, exception);
        };
        var errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 3L));
        errorHandler.addNotRetryableExceptions(JacksonException.class, IllegalArgumentException.class);
        return errorHandler;
    }

    // The Order Service declares these topics too. Declaring them here as well means this service
    // also works when it starts first; creating a topic that already exists does nothing.
    @Bean
    NewTopic orderEventsTopic() {
        return TopicBuilder.name(ORDER_EVENTS).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic orderEventsDltTopic() {
        return TopicBuilder.name(ORDER_EVENTS_DLT).partitions(3).replicas(1).build();
    }
}
