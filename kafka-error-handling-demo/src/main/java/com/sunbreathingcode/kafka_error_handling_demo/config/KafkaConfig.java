package com.sunbreathingcode.kafka_error_handling_demo.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaConfig {

    @Bean
    public NewTopic getOrders() {
        return TopicBuilder.name("orders").partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic getOrdersDlt() {
        return TopicBuilder.name("orders.DLT").partitions(3).replicas(1).build();
    }
}
