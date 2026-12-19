package com.sunbreathingcode.kafka_error_handling_demo.exception;

public class InvalidOrderException extends RuntimeException {
    public InvalidOrderException(String message) {
        super(message);
    }
}
