package com.sunbreathingcode.soft_delete;

import com.sunbreathingcode.soft_delete.controller.dto.ProjectResponse;
import com.sunbreathingcode.soft_delete.model.Project;
import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.service.ProjectService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
@Transactional
public class SoftDeleteTrapsTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private EntityManager em;

    @Test
    void nameCanBeReusedAfterDelete() {
        String name = "trap-" + UUID.randomUUID();

        ProjectResponse first = projectService.create(name);
        projectRepository.flush();
        projectService.delete(first.id(), "tester");
        projectRepository.flush();

        projectService.create(name);
        projectRepository.flush();
    }

    @Test
    void activeDuplicateIsStillBlocked() {
        String name = "trap-" + UUID.randomUUID();
        projectService.create(name);
        projectRepository.flush();

        assertThrows(DataIntegrityViolationException.class, () -> {
            projectService.create(name);
            projectRepository.flush();
        });
    }

    @Test
    void nativeQueryLeaksDeletedRowsUnlessConditionIsWrittenByHand() {
        String name = "trap-" + UUID.randomUUID();
        ProjectResponse created = projectService.create(name);
        projectRepository.flush();
        projectService.delete(created.id(), "tester");
        projectRepository.flush();
        em.clear();                                     // forget cached objects, so we really query the DB

        // Hibernate-generated query: restriction applied
        assertThat(projectRepository.findById(created.id())).isEmpty();

        // Native query: sent exactly as written, restriction NOT applied
        List<?> leaked = em.createNativeQuery(
                        "SELECT * FROM project WHERE id = :id", Project.class)
                .setParameter("id", created.id())
                .getResultList();
        assertThat(leaked).hasSize(1);                  // THE TRAP: the deleted row came back

        // The fix: write the condition yourself
        List<?> fixed = em.createNativeQuery(
                        "SELECT * FROM project WHERE id = :id AND deleted_at IS NULL", Project.class)
                .setParameter("id", created.id())
                .getResultList();
        assertThat(fixed).isEmpty();
    }
}
