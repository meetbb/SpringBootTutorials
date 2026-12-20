package com.sunbreathingcode.soft_delete;

import com.sunbreathingcode.soft_delete.controller.dto.TaskResponse;
import com.sunbreathingcode.soft_delete.controller.dto.TrashedProjectResponse;
import com.sunbreathingcode.soft_delete.exception.ResourceNotFoundException;
import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.service.ProjectService;
import com.sunbreathingcode.soft_delete.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
@Transactional
public class SoftDeleteRestoreTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private TaskService taskService;
    @Autowired
    private ProjectRepository projectRepository;

    @Test
    void restoreBringsBackOnlyTasksDeletedWithTheProject() {
        UUID projectId = projectService.create("restore-" + UUID.randomUUID()).id();
        UUID t1 = taskService.create(projectId, "t1").id();
        taskService.create(projectId, "t2");
        taskService.create(projectId, "t3");
        projectRepository.flush();

        taskService.delete(projectId, t1, "tester");        // t1 deleted on its own, earlier
        projectRepository.flush();
        projectService.delete(projectId, "tester");         // t2 and t3 go with the project

        projectService.restore(projectId);

        assertThat(taskService.list(projectId))
                .extracting(TaskResponse::title)
                .containsExactlyInAnyOrder("t2", "t3");     // t1 stays deleted
    }

    @Test
    void restoreFailsWhenNameWasTakenAgain() {
        String name = "restore-" + UUID.randomUUID();
        UUID oldId = projectService.create(name).id();
        projectRepository.flush();
        projectService.delete(oldId, "tester");
        projectRepository.flush();
        projectService.create(name);                        // new active project with the same name
        projectRepository.flush();

        assertThrows(DataIntegrityViolationException.class, () -> projectService.restore(oldId));
    }

    @Test
    void restoringAnActiveProjectIsNotFound() {
        UUID activeId = projectService.create("restore-" + UUID.randomUUID()).id();
        projectRepository.flush();

        assertThrows(ResourceNotFoundException.class, () -> projectService.restore(activeId));
    }

    @Test
    void deletedProjectAppearsInTrashWithAuditData() {
        UUID id = projectService.create("restore-" + UUID.randomUUID()).id();
        projectRepository.flush();
        projectService.delete(id, "tester");
        projectRepository.flush();

        assertThat(projectService.listTrash())
                .filteredOn(p -> p.id().equals(id))
                .singleElement()
                .extracting(TrashedProjectResponse::deletedBy)
                .isEqualTo("tester");
    }
}
