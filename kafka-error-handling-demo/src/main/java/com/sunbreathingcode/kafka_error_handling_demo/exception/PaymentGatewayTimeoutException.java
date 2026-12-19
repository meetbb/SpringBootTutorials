package com.sunbreathingcode.kafka_error_handling_demo.exception;

public class PaymentGatewayTimeoutException extends RuntimeException {
    public PaymentGatewayTimeoutException(String message) {
        super(message);
    }
}
