package com.sunbreathingcode.soft_delete.service;

import com.sunbreathingcode.soft_delete.controller.dto.ProjectResponse;
import com.sunbreathingcode.soft_delete.controller.dto.TrashedProjectResponse;
import com.sunbreathingcode.soft_delete.exception.ResourceNotFoundException;
import com.sunbreathingcode.soft_delete.model.Project;
import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
import com.sunbreathingcode.soft_delete.repository.TaskRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final Clock clock;
    private final TaskRepository taskRepository;

    @Transactional
    public ProjectResponse create(String name) {
        Project saved = projectRepository.save(new Project(name.trim(), clock.instant()));
        return toResponse(saved);
    }

    @Transactional(readOnly = true)
    public ProjectResponse get(UUID id) {
        return toResponse(findOrThrow(id));
    }

    @Transactional(readOnly = true)
    public List<ProjectResponse> list() {
        return projectRepository.findAllByOrderByCreatedAtAsc().stream().map(this::toResponse).toList();
    }

    @Transactional
    public ProjectResponse rename(UUID id, String newName) {
        Project project = findOrThrow(id);
        project.rename(newName.trim(), clock.instant());
        return toResponse(project);
    }

    @Transactional
    public void delete(UUID id, String deletedBy) {
        if (deletedBy == null || deletedBy.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "X-User header is required");
        }

        String by = deletedBy.trim();
        Instant now = clock.instant();
        Project project = findOrThrow(id);
        project.softDelete(by, now);
        taskRepository.softDeleteByProject(id, now, by);
    }

    @Transactional(readOnly = true)
    public List<TrashedProjectResponse> listTrash() {
        return projectRepository.findAllDeleted().stream()
                .map(p -> new TrashedProjectResponse(p.getId(), p.getName(), p.getDeletedAt(), p.getDeletedBy()))
                .toList();
    }

    @Transactional
    public ProjectResponse restore(UUID id) {
        taskRepository.restoreByProject(id);                                // 1. tasks first: needs the project's deleted_at
        int restored = projectRepository.restoreById(id, clock.instant());  // 2. then the project
        if (restored == 0) {
            throw new ResourceNotFoundException("Project not found in trash: " + id);
        }
        return toResponse(findOrThrow(id));                                 // visible again, so the normal lookup works
    }

    private Project findOrThrow(UUID id) {
        return projectRepository
                .findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + id));
    }

    private ProjectResponse toResponse(Project p) {
        return new ProjectResponse(p.getId(), p.getName(), p.getCreatedAt(), p.getUpdatedAt());
    }
}
