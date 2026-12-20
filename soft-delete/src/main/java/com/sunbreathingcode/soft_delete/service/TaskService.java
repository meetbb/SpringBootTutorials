package com.sunbreathingcode.soft_delete.service;

import com.sunbreathingcode.soft_delete.controller.dto.TaskResponse;
import com.sunbreathingcode.soft_delete.exception.ResourceNotFoundException;
import com.sunbreathingcode.soft_delete.model.Project;
import com.sunbreathingcode.soft_delete.model.Task;
import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.repository.TaskRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TaskService {

    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final Clock clock;

    @Transactional
    public TaskResponse create(UUID projectId, String title) {
        Project project = findProjectOrThrow(projectId);
        Task saved = taskRepository.save(new Task(project, title.trim(), clock.instant()));
        return toResponse(saved);
    }

    @Transactional(readOnly = true)
    public List<TaskResponse> list(UUID projectId) {
        findProjectOrThrow(projectId);
        return taskRepository.findAllByProjectIdOrderByCreatedAtAsc(projectId).stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public void delete(UUID projectId, UUID taskId, String deletedBy) {
        if (deletedBy == null || deletedBy.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "X-User header is required");
        }
        findProjectOrThrow(projectId);
        Task task = taskRepository.findByIdAndProjectId(taskId, projectId)
                .orElseThrow(() -> new ResourceNotFoundException("Task not found: " + taskId));
        task.softDelete(deletedBy.trim(), clock.instant());
    }

    private Project findProjectOrThrow(UUID projectId) {
        return projectRepository
                .findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + projectId));
    }

    private TaskResponse toResponse(Task task) {
        return new TaskResponse(task.getId(), task
                .getProject()
                .getId(), task.getTitle(), task.isDone(), task.getCreatedAt());
    }
}
