package com.sunbreathingcode.ride_hailing_service.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import static com.sunbreathingcode.ride_hailing_service.service.DriverSearchService.BUSY_KEY;

@Service
@RequiredArgsConstructor
public class DriverClaimService {

    private final StringRedisTemplate redis;

    // true only for the ONE caller that added the driver to the busy set
    public boolean tryClaim(String driverId) {
        Long added = redis.opsForSet().add(BUSY_KEY, driverId);
        return added != null && added == 1;
    }

    // Checkpoint 5 also calls this when a trip completes or is cancelled
    public void release(String driverId) {
        redis.opsForSet().remove(BUSY_KEY, driverId);
    }
}
