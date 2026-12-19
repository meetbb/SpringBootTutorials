package com.sunbreathingcode.kafka_error_handling_demo.config;

import com.sunbreathingcode.kafka_error_handling_demo.exception.InvalidOrderException;
import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

@Configuration
public class KafkaErrorHandlingConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandlingConfig.class);

    @Bean
    public DefaultErrorHandler errorHandler(KafkaTemplate<String, OrderEvent> kafkaTemplate) {
        // 3 retries: wait 1s, then 2s, then 4s
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate, (record, ex) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(3);
        backOff.setInitialInterval(1000L);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(10_000L);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);

        // permanent failure: do not retry, give up immediately
        handler.addNotRetryableExceptions(InvalidOrderException.class);

        // log every failed delivery attempt
        handler.setRetryListeners(((record, ex, deliveryAttempt) -> {
            assert ex != null;
            log.warn("Delivery attempt {} failed for key={} partition={} offset={}: {}", deliveryAttempt, record.key(), record.partition(), record.offset(), ex.getMessage());
        }));
        return handler;
    }
}
