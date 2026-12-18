package com.sunbreathingcode.secure_file_upload.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class FileUploadedProducer {

    public static final String TOPIC = "file.uploaded";

    private static final Logger log = LoggerFactory.getLogger(FileUploadedProducer.class);

    private final KafkaTemplate<String, String> kafkaTemplate;

    public FileUploadedProducer(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void send(UUID fileId) {
        String id = fileId.toString();
        kafkaTemplate.send(TOPIC, id, id).whenComplete((result, ex) -> {
            if (ex != null) {
                log.warn("Could not publish scan request for {}; sweeper will retry", id, ex);
            }
        });
    }
}