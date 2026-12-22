package com.sunbreathingcode.caching_demo;

import com.sunbreathingcode.caching_demo.config.CacheConfig;
import com.sunbreathingcode.caching_demo.dto.ProductRequest;
import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import com.sunbreathingcode.caching_demo.model.Product;
import com.sunbreathingcode.caching_demo.repository.ProductRepository;
import com.sunbreathingcode.caching_demo.service.ProductService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Runs against real Postgres and Redis started by Testcontainers (random ports),
 * so it never touches the docker-compose database. Docker must be running.
 *
 * Why Awaitility: with Lettuce, @CachePut and @CacheEvict are non-blocking. The method can
 * return before Redis has executed the write. In a tight loop we measured an old value on the
 * very next read in about 15-25% of iterations, always correct within 300 ms. The TTL is the
 * backstop for a write that is lost, so we assert "eventually", not "instantly".
 */
@SpringBootTest
@Testcontainers
class ProductCachingTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7").withExposedPorts(6379);

    @Autowired
    ProductService productService;

    @Autowired
    CacheManager cacheManager;

    // A spy wraps the real repository, so we can count how often the DB is really asked.
    @MockitoSpyBean
    ProductRepository productRepository;

    @BeforeEach
    void cleanCache() {
        cacheManager.getCache(CacheConfig.PRODUCTS_CACHE).clear();
        Mockito.clearInvocations(productRepository);
    }

    // Insert straight through the repository so the cache stays empty for this id.
    private Long newProductId(String name, String price) {
        Product saved = productRepository.save(new Product(name, new BigDecimal(price), "test"));
        Mockito.clearInvocations(productRepository);
        return saved.getId();
    }

    @Test
    void secondReadIsServedFromCache() {
        Long id = newProductId("Cached Mug", "10.00");

        productService.findById(id);
        productService.findById(id);

        verify(productRepository, times(1)).findById(id);
    }

    @Test
    void updateIsVisibleOnNextRead() {
        Long id = newProductId("Old Name", "10.00");
        productService.findById(id); // fills the cache with the old price

        productService.update(id, new ProductRequest("New Name", new BigDecimal("99.00"), "test"));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            Optional<ProductResponse> read = productService.findById(id);
            assertThat(read).isPresent();
            assertThat(read.get().price()).isEqualByComparingTo("99.00");
            assertThat(read.get().name()).isEqualTo("New Name");
        });
    }

    @Test
    void deleteEvictsTheCachedProduct() {
        Long id = newProductId("Doomed", "5.00");
        productService.findById(id);
        Cache cache = cacheManager.getCache(CacheConfig.PRODUCTS_CACHE);
        assertThat(cache.get(id)).isNotNull();

        productService.delete(id);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(cache.get(id)).isNull());
        assertThat(productService.findById(id)).isEmpty();
    }

    @Test
    void missingIdIsOnlyLookedUpOnce() {
        long missing = 987_654L;

        assertThat(productService.findById(missing)).isEmpty();
        assertThat(productService.findById(missing)).isEmpty();

        verify(productRepository, times(1)).findById(missing);
    }

    @Test
    void parallelColdReadsLoadFromTheDatabaseOnce() throws Exception {
        Long id = newProductId("Hot Item", "20.00");
        int callers = 10;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch go = new CountDownLatch(1);

        List<Future<Optional<ProductResponse>>> results = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return productService.findById(id);
            }));
        }
        go.countDown();
        for (Future<Optional<ProductResponse>> result : results) {
            assertThat(result.get(10, TimeUnit.SECONDS)).isPresent();
        }
        pool.shutdown();

        verify(productRepository, times(1)).findById(id);
    }
}
