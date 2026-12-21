package com.sunbreathingcode.caching_demo.dto;

import com.sunbreathingcode.caching_demo.model.Product;

import java.math.BigDecimal;
import java.time.Instant;

public record ProductResponse(Long id, String name, BigDecimal price, String description, Instant updatedAt) {
    public static ProductResponse from(Product product) {
        return new ProductResponse(product.getId(), product.getName(), product.getPrice(), product.getDescription(), product.getUpdatedAt());
    }
}
