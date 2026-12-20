package com.sunbreathingcode.soft_delete.repository;

import com.sunbreathingcode.soft_delete.model.Task;
import jakarta.transaction.Transactional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TaskRepository extends JpaRepository<Task, UUID> {

    List<Task> findAllByProjectIdOrderByCreatedAtAsc(UUID projectId);

    Optional<Task> findByIdAndProjectId(UUID id, UUID projectId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE task SET deleted_at = :at, deleted_by = :by " +
            "WHERE project_id = :projectId AND deleted_at IS NULL",
            nativeQuery = true)
    int softDeleteByProject(@Param("projectId") UUID projectId, @Param("at") Instant at, @Param("by") String by);

    // Restores only the tasks that were deleted together with the project:
    // their deleted_at equals the project's deleted_at.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE task SET deleted_at = NULL, deleted_by = NULL " +
            "WHERE project_id = :projectId " +
            "AND deleted_at = (SELECT p.deleted_at FROM project p " +
            "                  WHERE p.id = :projectId AND p.deleted_at IS NOT NULL)",
            nativeQuery = true)
    int restoreByProject(@Param("projectId") UUID projectId);

    @Transactional
    @Modifying
    @Query(value = "DELETE FROM task WHERE id IN (" +
            "  SELECT id FROM task " +
            "  WHERE deleted_at IS NOT NULL AND deleted_at < :cutoff " +
            "  LIMIT :batchSize)",
            nativeQuery = true)
    int purgeBatch(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);
}
