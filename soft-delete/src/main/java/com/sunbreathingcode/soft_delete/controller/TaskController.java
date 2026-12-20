package com.sunbreathingcode.soft_delete.controller;

import com.sunbreathingcode.soft_delete.controller.dto.TaskRequest;
import com.sunbreathingcode.soft_delete.controller.dto.TaskResponse;
import com.sunbreathingcode.soft_delete.service.TaskService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/projects/{projectId}/tasks")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService taskService;

    @PostMapping
    public ResponseEntity<TaskResponse> create(@PathVariable UUID projectId, @Valid @RequestBody TaskRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(taskService.create(projectId, request.title()));
    }

    @GetMapping
    public List<TaskResponse> list(@PathVariable UUID projectId) {
        return taskService.list(projectId);
    }

    @DeleteMapping("/{taskId}")
    public ResponseEntity<Void> delete(@PathVariable UUID projectId, @PathVariable UUID taskId, @RequestHeader("X-User") String user) {
        taskService.delete(projectId, taskId, user);
        return ResponseEntity.noContent().build();
    }
}
