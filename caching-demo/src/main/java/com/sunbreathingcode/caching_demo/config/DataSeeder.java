package com.sunbreathingcode.caching_demo.config;

import com.sunbreathingcode.caching_demo.model.Product;
import com.sunbreathingcode.caching_demo.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

@Component
@RequiredArgsConstructor
public class DataSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);
    private final ProductRepository productRepository;

    @Override
    public void run(String... args) throws Exception {
        if (productRepository.count() > 0) {
            return;
        }
        productRepository.saveAll(List.of(new Product("Mechanical Keyboard", new BigDecimal("129.99"), "Hot-swappable, 75% layout"), new Product("USB-C Hub", new BigDecimal("49.50"), "7 ports with HDMI"), new Product("Monitor Stand", new BigDecimal("39.00"), "Aluminium, adjustable height"), new Product("Webcam 1080p", new BigDecimal("59.90"), "Built-in microphone"), new Product("Desk Mat", new BigDecimal("24.00"), "900 x 400 mm, felt")));
        log.info("Seeded {} products", productRepository.count());
    }
}
