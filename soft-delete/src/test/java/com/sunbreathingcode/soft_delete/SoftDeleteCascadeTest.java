package com.sunbreathingcode.soft_delete;

import com.sunbreathingcode.soft_delete.model.Task;
import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.repository.TaskRepository;
import com.sunbreathingcode.soft_delete.service.ProjectService;
import com.sunbreathingcode.soft_delete.service.TaskService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
@Transactional
public class SoftDeleteCascadeTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private EntityManager em;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskRepository taskRepository;

    @Test
    void cascadeStampsProjectAndTasksWithTheSameTimestamp() {
        UUID projectId = projectService.create("cascade-" + UUID.randomUUID()).id();
        taskService.create(projectId, "t1");
        taskService.create(projectId, "t2");
        taskService.create(projectId, "t3");
        projectRepository.flush();

        projectService.delete(projectId, "tester");
        em.clear();

        Number matching = (Number) em
                .createNativeQuery("SELECT count(*) FROM task t JOIN project p ON p.id = t.project_id " + "WHERE p.id = :id AND t.deleted_at = p.deleted_at")
                .setParameter("id", projectId)
                .getSingleResult();
        assertThat(matching.intValue()).isEqualTo(3);
    }

    @Test
    void taskWithDeletedParentFailsToLoadItsProject() {
        UUID projectId = projectService.create("orphan-" + UUID.randomUUID()).id();
        UUID taskId = taskService.create(projectId, "t1").id();
        projectRepository.flush();

        // Delete ONLY the project, directly in SQL (no cascade)
        em.createNativeQuery("UPDATE project SET deleted_at = now() WHERE id = :id")
                .setParameter("id", projectId).executeUpdate();
        em.clear();

        Task task = taskRepository.findById(taskId).orElseThrow();   // the task itself is still "active"
        assertThrows(RuntimeException.class, () -> task.getProject().getName());
    }
}
