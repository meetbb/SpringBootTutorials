package com.sunbreathingcode.kafka_error_handling_demo.producer;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
public class OrderProducer {

    public static final String ORDER_TOPIC = "orders";

    private static final Logger log = LoggerFactory.getLogger(OrderProducer.class);

    private final KafkaTemplate<String, OrderEvent> kafkaTemplate;

    public OrderProducer(KafkaTemplate<String, OrderEvent> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void publish(OrderEvent event) {
        kafkaTemplate.send(ORDER_TOPIC, event.orderId(), event).whenComplete((result, ex) -> {
            if (ex != null) {
                log.error("Failed to publish order {}", event.orderId(), ex);
            } else {
                log.info("Sent order {} -> partition {}, offset {}", event.orderId(), result
                        .getRecordMetadata()
                        .partition(), result.getRecordMetadata().offset());
            }
        });
    }
}
