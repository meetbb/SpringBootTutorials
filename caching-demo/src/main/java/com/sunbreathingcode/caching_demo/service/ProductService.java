package com.sunbreathingcode.caching_demo.service;

import com.sunbreathingcode.caching_demo.config.CacheConfig;
import com.sunbreathingcode.caching_demo.dto.ProductRequest;
import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import com.sunbreathingcode.caching_demo.exception.ProductNotFoundException;
import com.sunbreathingcode.caching_demo.model.Product;
import com.sunbreathingcode.caching_demo.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class ProductService {

    private static final Logger log = LoggerFactory.getLogger(ProductService.class);

    private final ProductRepository productRepository;

    // Optional so "not found" is cached too (Spring stores Optional.empty() as a null marker).
    // sync = true: on a miss only one caller loads the value, the rest wait for it.
    @Cacheable(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id", sync = true)
    public Optional<ProductResponse> findById(Long id) {
        long start = System.nanoTime();

        Optional<ProductResponse> response = productRepository
                .findById(id)
                .map(ProductResponse::from);

        simulateSlowQuery();

        long tookMs = (System.nanoTime() - start) / 1_000_000;
        log.info("DB read for product {} took {} ms", id, tookMs);
        return response;
    }

    // No @Transactional on purpose: each repository call commits on its own,
    // so the DB commit finishes before Spring updates the cache.
    // @CachePut replaces a cached "not found" marker if someone asked for this id before it existed.
    @CachePut(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#result.id")
    public ProductResponse create(ProductRequest request) {
        Product saved = productRepository.save(
                new Product(request.name(), request.price(), request.description()));
        return ProductResponse.from(saved);
    }

    // Reads from the repository (source of truth), never from the cached getById.
    // saveAndFlush so @UpdateTimestamp is applied before we build the DTO.
    @CachePut(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id")
    public ProductResponse update(Long id, ProductRequest request) {
        Product product = productRepository.findById(id)
                .orElseThrow(() -> new ProductNotFoundException(id));
        product.setName(request.name());
        product.setPrice(request.price());
        product.setDescription(request.description());
        return ProductResponse.from(productRepository.saveAndFlush(product));
    }

    @CacheEvict(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id")
    public void delete(Long id) {
        if (!productRepository.existsById(id)) {
            throw new ProductNotFoundException(id);
        }
        productRepository.deleteById(id);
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
