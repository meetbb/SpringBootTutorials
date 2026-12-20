package com.sunbreathingcode.soft_delete.job;

import com.sunbreathingcode.soft_delete.service.PurgeService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PurgeJob {

    private static final Logger log = LoggerFactory.getLogger(PurgeJob.class);
    private final PurgeService purgeService;

    @Scheduled(cron = "${softdelete.purge.cron}")
    public void run() {
        try {
            purgeService.purgeExpired();
        } catch (RuntimeException e) {
            log.error("Purge failed: will retry on the next run", e);
        }
    }
}
