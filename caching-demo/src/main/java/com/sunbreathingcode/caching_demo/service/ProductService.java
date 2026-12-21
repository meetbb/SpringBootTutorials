package com.sunbreathingcode.caching_demo.service;

import com.sunbreathingcode.caching_demo.config.CacheConfig;
import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import com.sunbreathingcode.caching_demo.exception.ProductNotFoundException;
import com.sunbreathingcode.caching_demo.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProductService {

    private static final Logger log = LoggerFactory.getLogger(ProductService.class);

    private final ProductRepository productRepository;

    @Cacheable(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id")
    public ProductResponse getById(Long id) {
        long start = System.nanoTime();

        ProductResponse response = productRepository
                .findById(id)
                .map(ProductResponse::from)
                .orElseThrow(() -> new ProductNotFoundException(id));

        simulateSlowQuery();

        long tookMs = (System.nanoTime() - start) / 1_000_000;
        log.info("DB read for product {} took {} ms", id, tookMs);
        return response;
    }

    private void simulateSlowQuery() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while simulating slow query", ex);
        }
    }
}
