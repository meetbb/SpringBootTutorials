package com.sunbreathingcode.secure_file_upload.config;

import com.sunbreathingcode.secure_file_upload.service.FileUploadedProducer;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaConfig {

    @Bean
    public NewTopic fileUploadedTopic() {
        return TopicBuilder.name(FileUploadedProducer.TOPIC).partitions(3).replicas(1).build();
    }
}
