package com.sunbreathingcode.kafka_error_handling_demo.service;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    public void charge(OrderEvent event) {
        log.info("Charging customer {} amount {} for order {} ", event.customerId(), event.amount(), event.orderId());
    }
}
