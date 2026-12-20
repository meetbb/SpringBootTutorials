package com.sunbreathingcode.soft_delete.controller;

import com.sunbreathingcode.soft_delete.controller.dto.ProjectResponse;
import com.sunbreathingcode.soft_delete.controller.dto.TrashedProjectResponse;
import com.sunbreathingcode.soft_delete.service.ProjectService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/trash/projects")
@RequiredArgsConstructor
public class TrashController {

    private final ProjectService projectService;

    @GetMapping
    public List<TrashedProjectResponse> list() {
        return projectService.listTrash();
    }

    @PostMapping("/{id}/restore")
    public ProjectResponse restore(@PathVariable UUID id) {
        return projectService.restore(id);
    }
}
