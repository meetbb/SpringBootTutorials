package com.sunbreathingcode.kafka_error_handling_demo.model;

import java.math.BigDecimal;

public record OrderEvent(String orderId, String customerId, BigDecimal amount, String scenario) {

}
