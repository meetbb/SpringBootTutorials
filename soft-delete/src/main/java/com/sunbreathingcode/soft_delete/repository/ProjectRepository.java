package com.sunbreathingcode.soft_delete.repository;

import com.sunbreathingcode.soft_delete.model.Project;
import jakarta.transaction.Transactional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface ProjectRepository extends JpaRepository<Project, UUID> {

    List<Project> findAllByOrderByCreatedAtAsc();

    // Intentionally ignores @SQLRestriction: this is the trash view.
    @Query(value = "SELECT * FROM project WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC",
            nativeQuery = true)
    List<Project> findAllDeleted();

    // Intentionally ignores @SQLRestriction: the project is hidden, so we can't load it.
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE project SET deleted_at = NULL, deleted_by = NULL, updated_at = :now " +
            "WHERE id = :id AND deleted_at IS NOT NULL",
            nativeQuery = true)
    int restoreById(@Param("id") UUID id, @Param("now") Instant now);

    @Transactional
    @Modifying
    @Query(value = "DELETE FROM project WHERE id IN (" +
            "  SELECT p.id FROM project p " +
            "  WHERE p.deleted_at IS NOT NULL AND p.deleted_at < :cutoff " +
            "    AND NOT EXISTS (SELECT 1 FROM task t WHERE t.project_id = p.id) " +
            "  LIMIT :batchSize)",
            nativeQuery = true)
    int purgeBatch(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);
}
