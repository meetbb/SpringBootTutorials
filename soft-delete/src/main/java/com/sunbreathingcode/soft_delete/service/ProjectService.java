package com.sunbreathingcode.soft_delete.service;

import com.sunbreathingcode.soft_delete.controller.dto.ProjectResponse;
import com.sunbreathingcode.soft_delete.exception.ResourceNotFoundException;
import com.sunbreathingcode.soft_delete.model.Project;
import com.sunbreathingcode.soft_delete.repository.ProjectRepository;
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
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final Clock clock;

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
        Project project = findOrThrow(id);
        project.softDelete(deletedBy.trim(), clock.instant());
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
