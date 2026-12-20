package com.sunbreathingcode.soft_delete;

import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.repository.TaskRepository;
import com.sunbreathingcode.soft_delete.service.ProjectService;
import com.sunbreathingcode.soft_delete.service.PurgeService;
import com.sunbreathingcode.soft_delete.service.TaskService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IMPORTANT: keep @Transactional on this class. A purge with a future cutoff would otherwise
 * hard-delete EVERY soft-deleted row in the dev database. With it, everything rolls back.
 */
@SpringBootTest
@Transactional
public class SoftDeletePurgeTest {

    @Autowired
    private PurgeService purgeService;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private TaskService taskService;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private EntityManager em;
    @Autowired
    private Clock clock;

    // Everything deleted so far counts as "expired"
    private Instant futureCutoff() {
        return clock.instant().plusSeconds(60);
    }

    private long count(String table, String column, UUID id) {
        projectRepository.flush();
        return ((Number) em
                .createNativeQuery("SELECT count(*) FROM " + table + " WHERE " + column + " = :id")
                .setParameter("id", id)
                .getSingleResult()).longValue();
    }

    @Test
    void expiredProjectAndItsTasksAreRemoved() {
        UUID projectId = projectService.create("purge-" + UUID.randomUUID()).id();
        taskService.create(projectId, "t1");
        taskService.create(projectId, "t2");
        projectRepository.flush();
        projectService.delete(projectId, "tester");
        projectRepository.flush();

        purgeService.purgeOlderThan(futureCutoff());

        assertThat(count("project", "id", projectId)).isZero();
        assertThat(count("task", "project_id", projectId)).isZero();
    }

    @Test
    void recentlyDeletedRowsAreKept() {
        UUID projectId = projectService.create("purge-" + UUID.randomUUID()).id();
        taskService.create(projectId, "t1");
        taskService.create(projectId, "t2");
        projectRepository.flush();
        projectService.delete(projectId, "tester");
        projectRepository.flush();

        purgeService.purgeOlderThan(clock.instant().minus(Duration.ofDays(30)));

        assertThat(count("project", "id", projectId)).isEqualTo(1);
        assertThat(count("task", "project_id", projectId)).isEqualTo(2);
    }

    @Test
    void activeRowsAreNeverTouched() {
        UUID projectId = projectService.create("purge-" + UUID.randomUUID()).id();
        taskService.create(projectId, "t1");
        projectRepository.flush();

        purgeService.purgeOlderThan(futureCutoff());

        assertThat(count("project", "id", projectId)).isEqualTo(1);
        assertThat(count("task", "project_id", projectId)).isEqualTo(1);
    }

    @Test
    void projectWithAnActiveTaskIsSkippedInsteadOfFailing() {
        UUID projectId = projectService.create("purge-" + UUID.randomUUID()).id();
        taskService.create(projectId, "t1");
        projectRepository.flush();

        // Inconsistent state: only the project is deleted, no cascade (same trick as the trap 5 test)
        em.createNativeQuery("UPDATE project SET deleted_at = now() WHERE id = :id")
                .setParameter("id", projectId)
                .executeUpdate();

        purgeService.purgeOlderThan(futureCutoff());     // must not throw a foreign key error

        assertThat(count("project", "id", projectId)).isEqualTo(1);
        assertThat(count("task", "project_id", projectId)).isEqualTo(1);
    }

    @Test
    void purgeLoopsOverSeveralBatches() {
        UUID projectId = projectService.create("purge-" + UUID.randomUUID()).id();
        for (int i = 0; i < 5; i++) {
            taskService.create(projectId, "t" + i);
        }
        projectRepository.flush();
        projectService.delete(projectId, "tester");
        projectRepository.flush();

        // Batch size 2: needs at least 3 rounds to remove 5 tasks
        PurgeService smallBatches = new PurgeService(taskRepository, projectRepository, clock, 30, 2);
        smallBatches.purgeOlderThan(futureCutoff());

        assertThat(count("task", "project_id", projectId)).isZero();
        assertThat(count("project", "id", projectId)).isZero();
    }
}
