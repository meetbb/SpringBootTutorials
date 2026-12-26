package com.sunbreathingcode.ride_hailing_service.service;

import com.sunbreathingcode.ride_hailing_service.exception.RateLimitExceededException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class DriverUpdateRateLimiter {

    private static final String KEY_PREFIX = "drivers:ratelimit:";

    private final StringRedisTemplate redis;
    private final Duration minInterval;

    public DriverUpdateRateLimiter(StringRedisTemplate redis, @Value("${app.location.min-interval-ms:1000}") long minIntervalMs) {
        this.redis = redis;
        this.minInterval = Duration.ofMillis(minIntervalMs);
    }

    public void checkAllowed(String driverId) {
        if (minInterval.compareTo(Duration.ZERO) <= 0) {
            return;
        }

        Boolean accepted = redis.opsForValue().setIfAbsent(KEY_PREFIX + driverId, "1", minInterval);
        if (!Boolean.TRUE.equals(accepted)) {
            long retryAfterSeconds = Math.max(1, (minInterval.toMillis() + 999) / 1000);
            throw new RateLimitExceededException(driverId, retryAfterSeconds);
        }
    }
}
