package com.sunbreathingcode.kafka_error_handling_demo.service;

import com.sunbreathingcode.kafka_error_handling_demo.exception.InvalidOrderException;
import com.sunbreathingcode.kafka_error_handling_demo.exception.PaymentGatewayTimeoutException;
import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private static final int TRANSIENT_FAILURES = 2;

    // How many times each orderId has been attempted (to simulate a flaky gateway)
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();

    public void charge(OrderEvent event) {
        int attempt = attempts.computeIfAbsent(event.orderId(), id -> new AtomicInteger()).incrementAndGet();
        log.info("Charge attempt #{} for order {} (scenario={}) ", attempt, event.orderId(), event.scenario());

        if ("INVALID".equals(event.scenario())) {
            throw new InvalidOrderException("Order " + event.orderId() + " is invalid");
        }

        if ("TRANSIENT".equals(event.scenario()) && attempt <= TRANSIENT_FAILURES) {
            throw new PaymentGatewayTimeoutException("Gateway timed out for " + event.orderId());
        }

        if ("TRANSIENT_FOREVER".equals(event.scenario())) {
            throw new PaymentGatewayTimeoutException("Gateway is down for " + event.orderId());
        }
        log.info("Charged order {} ", event.orderId());
    }
}
