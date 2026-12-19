package com.sunbreathingcode.kafka_error_handling_demo.consumer;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import com.sunbreathingcode.kafka_error_handling_demo.producer.OrderProducer;
import com.sunbreathingcode.kafka_error_handling_demo.service.PaymentService;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OrderConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderConsumer.class);

    private final PaymentService paymentService;

    @KafkaListener(topics = OrderProducer.ORDER_TOPIC, groupId = "order-processor")
    public void onOrder(ConsumerRecord<String, OrderEvent> record) {
        log.info("Received key={} partition={} offset={}", record.key(), record.partition(), record.offset());
        paymentService.charge(record.value());
    }

}
