package com.sunbreathingcode.kafka_error_handling_demo.controller;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import com.sunbreathingcode.kafka_error_handling_demo.producer.OrderProducer;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class OrderController {

    private final OrderProducer orderProducer;

    @PostMapping("/orders")
    public ResponseEntity<Void> placeOrder(@RequestBody OrderEvent event) {
        orderProducer.publish(event);
        return ResponseEntity.accepted().build();
    }
}
