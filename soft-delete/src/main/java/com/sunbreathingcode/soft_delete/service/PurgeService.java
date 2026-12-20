package com.sunbreathingcode.soft_delete.service;

import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.repository.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.IntSupplier;

@Service
public class PurgeService {

    private static final Logger log = LoggerFactory.getLogger(PurgeService.class);

    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final Clock clock;
    private final int retentionDays;
    private final int batchSize;

    public PurgeService(TaskRepository taskRepository,
                        ProjectRepository projectRepository,
                        Clock clock,
                        @Value("${softdelete.retention-days}") int retentionDays,
                        @Value("${softdelete.purge.batch-size}") int batchSize) {
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.clock = clock;
        this.retentionDays = retentionDays;
        this.batchSize = batchSize;
    }

    public PurgeResult purgeExpired() {
        return purgeOlderThan(clock.instant().minus(Duration.ofDays(retentionDays)));
    }

    public PurgeResult purgeOlderThan(Instant cutoff) {
        int tasks = inBatches(() -> taskRepository.purgeBatch(cutoff, batchSize));        // children first
        int projects = inBatches(() -> projectRepository.purgeBatch(cutoff, batchSize));  // then parents
        log.info("Purge finished: {} tasks, {} projects removed (cutoff {})", tasks, projects, cutoff);
        return new PurgeResult(tasks, projects);
    }

    private int inBatches(IntSupplier batch) {
        int total = 0;
        int removed;
        do {
            removed = batch.getAsInt();
            total += removed;
        } while (removed >= batchSize);
        return total;
    }
}