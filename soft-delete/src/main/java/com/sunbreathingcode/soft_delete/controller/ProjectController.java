package com.sunbreathingcode.soft_delete.controller;

import com.sunbreathingcode.soft_delete.controller.dto.ProjectRequest;
import com.sunbreathingcode.soft_delete.controller.dto.ProjectResponse;
import com.sunbreathingcode.soft_delete.service.ProjectService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/projects")
@RequiredArgsConstructor
public class ProjectController {

    private final ProjectService projectService;

    @PostMapping
    public ResponseEntity<ProjectResponse> create(@Valid @RequestBody ProjectRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(projectService.create(request.name()));
    }

    @GetMapping
    public List<ProjectResponse> list() {
        return projectService.list();
    }

    @GetMapping("/{id}")
    public ProjectResponse get(@PathVariable UUID id) {
        return projectService.get(id);
    }

    @PutMapping("/{id}")
    public ProjectResponse rename(@PathVariable UUID id, @Valid @RequestBody ProjectRequest request) {
        return projectService.rename(id, request.name());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, @RequestHeader("X-User") String user) {
        projectService.delete(id, user);
        return ResponseEntity.noContent().build();
    }
}