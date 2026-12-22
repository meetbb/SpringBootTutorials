package com.sunbreathingcode.caching_demo.config;

import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;

import java.time.Duration;

@Configuration
@EnableCaching
public class CacheConfig {

    public static final String PRODUCTS_CACHE = "products";

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory) {
        RedisCacheConfiguration defaults = RedisCacheConfiguration
                .defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(10))
                .prefixCacheNameWith("v1:");

        RedisCacheConfiguration productsConfig = defaults.serializeValuesWith(SerializationPair.fromSerializer(new JacksonJsonRedisSerializer<>(ProductResponse.class)));

        // Locking writer: makes @Cacheable(sync = true) really single-flight
        // (the default non-locking writer let 20 parallel cold reads all hit the DB).
        RedisCacheWriter writer = RedisCacheWriter.lockingRedisCacheWriter(connectionFactory);

        return RedisCacheManager
                .builder(writer)
                .cacheDefaults(defaults)
                .withCacheConfiguration(PRODUCTS_CACHE, productsConfig)
                .enableStatistics()
                .build();
    }
}
