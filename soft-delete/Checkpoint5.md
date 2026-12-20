## Checkpoint 5: Tasks and cascading soft delete

**Recap:**
- **Checkpoint 3:** `Project` hides deleted rows with `@SQLRestriction`, and the service sets `deleted_by` and `deleted_at` through `softDelete(...)`.
- **Checkpoint 4:** three tests show that a deleted name can be reused, an active duplicate is blocked, and native SQL leaks deleted rows. Trap 5 is still open: a `Task` that points at a deleted `Project` can fail to load.

**What we'll do**
1. Add a `Task` entity and its repository.
2. Add task endpoints: create, list, delete one.
3. Make a project delete also hide its tasks, in one transaction with one shared timestamp.
4. Prove it with tests, including trap 5.

### Design decisions

1. **No `CascadeType.REMOVE`, and no task list on `Project`.** Hibernate's cascade loads every child into memory and deletes them one by one. With 50,000 tasks that is slow and heavy. We send **one UPDATE statement** instead. `Task` points to `Project`, and `Project` knows nothing about its tasks.
2. **One transaction, one timestamp.** `ProjectService.delete` makes a single `Instant` and gives the same value to the project and to its tasks. Either everything is hidden or nothing is.
3. **Why the shared timestamp matters.** Suppose a user deletes task T1 on Monday and the whole project on Friday. Restoring the project must bring back T2 and T3 but **not** T1. Because the cascade stamped T2 and T3 with the project's exact `deleted_at`, restore can say "restore tasks whose `deleted_at` equals the project's". We build that in Checkpoint 6.
4. **Alternative: a `deleted_batch_id`.** A UUID shared by everything deleted in one action is more explicit and doesn't rely on timestamps matching. Name it as the more robust design. Timestamp equality is enough for us.
5. **A deleted project gives 404 for its task endpoints.** We always load the project first, and `@SQLRestriction` hides it if it's deleted.

### Step 1: The `Task` entity

Create `model/Task.java`:

```java
@Entity
@Table(name = "task")
@SQLDelete(sql = "UPDATE task SET deleted_at = now() WHERE id = ?")
@SQLRestriction("deleted_at IS NULL")
public class Task extends SoftDeletable {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "project_id", nullable = false, updatable = false)
    private Project project;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false)
    private boolean done;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Task() { }

    public Task(Project project, String title, Instant now) {
        this.project = project;
        this.title = title;
        this.done = false;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public Project getProject() { return project; }
    public String getTitle() { return title; }
    public boolean isDone() { return done; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
```

- `FetchType.LAZY` means the project isn't loaded until you use it. This is what makes trap 5 possible.
- `updatable = false` on the join column means a task can never move to another project.
- It has the same two annotations as `Project`, because the pattern belongs to every soft-deletable entity.

### Step 2: The repository

Create `repository/TaskRepository.java`:

```java
public interface TaskRepository extends JpaRepository<Task, UUID> {

    List<Task> findAllByProjectIdOrderByCreatedAtAsc(UUID projectId);

    Optional<Task> findByIdAndProjectId(UUID id, UUID projectId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Task t SET t.deletedAt = :at, t.deletedBy = :by " +
           "WHERE t.project.id = :projectId AND t.deletedAt IS NULL")
    int softDeleteByProject(@Param("projectId") UUID projectId,
                            @Param("at") Instant at,
                            @Param("by") String by);
}
```

- `findByIdAndProjectId` makes sure a task is only reachable through its own project. Asking for a task under the wrong project gives 404.
- The bulk query **writes `t.deletedAt IS NULL` itself**, as we agreed in trap 3. It also means tasks that were deleted earlier keep their own, older timestamp.
- `flushAutomatically = true` sends pending changes (the project's soft delete) before the bulk update runs.
- `clearAutomatically = true` empties Hibernate's cache after the update. A bulk update bypasses the cache, so objects already in memory would otherwise show the old, undeleted state.
- Because of that clear, **the order in the service matters** (Step 5).

### Step 3: Request and response objects

In `controller/dto/`:

```java
public record TaskRequest(@NotBlank @Size(max = 200) String title) {}

public record TaskResponse(UUID id, UUID projectId, String title, boolean done, Instant createdAt) {}
```

### Step 4: The task service

Create `service/TaskService.java`:

```java
@Service
public class TaskService {

    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final Clock clock;

    public TaskService(TaskRepository taskRepository,
                       ProjectRepository projectRepository,
                       Clock clock) {
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.clock = clock;
    }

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
        return projectRepository.findById(projectId)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + projectId));
    }

    private TaskResponse toResponse(Task t) {
        return new TaskResponse(t.getId(), t.getProject().getId(), t.getTitle(), t.isDone(), t.getCreatedAt());
    }
}
```

`findProjectOrThrow` goes through `findById`, so a deleted project can't get new tasks, and its tasks can't be listed. That's the "404 for free" from decision 5.

### Step 5: The cascade in `ProjectService.delete`

First, add `TaskRepository` to `ProjectService` as a new hand-written constructor parameter and field. Then change `delete` to:

```java
@Transactional
public void delete(UUID id, String deletedBy) {
    if (deletedBy == null || deletedBy.isBlank()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "X-User header is required");
    }
    String by = deletedBy.trim();
    Instant now = clock.instant();                 // ONE timestamp for everything

    Project project = findOrThrow(id);
    project.softDelete(by, now);                   // 1. the project (written when flushed)
    taskRepository.softDeleteByProject(id, now, by); // 2. its tasks, one UPDATE
}
```

**Why this order:** `softDeleteByProject` is configured to flush first and clear the cache afterwards. If we had called it **before** `project.softDelete(...)`, the clear would detach the `project` object, and the later change would silently never be saved. Calling it second makes the flush write the project's change first, and then the clear is harmless.

### Step 6: The task controller

Create `controller/TaskController.java`:

```java
@RestController
@RequestMapping("/api/projects/{projectId}/tasks")
public class TaskController {

    private final TaskService taskService;

    public TaskController(TaskService taskService) {
        this.taskService = taskService;
    }

    @PostMapping
    public ResponseEntity<TaskResponse> create(@PathVariable UUID projectId,
                                               @Valid @RequestBody TaskRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(taskService.create(projectId, request.title()));
    }

    @GetMapping
    public List<TaskResponse> list(@PathVariable UUID projectId) {
        return taskService.list(projectId);
    }

    @DeleteMapping("/{taskId}")
    public ResponseEntity<Void> delete(@PathVariable UUID projectId,
                                       @PathVariable UUID taskId,
                                       @RequestHeader("X-User") String user) {
        taskService.delete(projectId, taskId, user);
        return ResponseEntity.noContent().build();
    }
}
```

### Step 7: Automated tests

Create `src/test/java/com/meet/softdelete/SoftDeleteCascadeTest.java`. Same setup as last time (`@SpringBootTest`, `@Transactional` so everything rolls back), with `ProjectService`, `TaskService`, `TaskRepository` and `EntityManager` autowired.

**Test 1: the cascade uses one timestamp.**

```java
@Test
void cascadeStampsProjectAndTasksWithTheSameTimestamp() {
    UUID projectId = projectService.create("cascade-" + UUID.randomUUID()).id();
    taskService.create(projectId, "t1");
    taskService.create(projectId, "t2");
    taskService.create(projectId, "t3");
    projectRepository.flush();

    projectService.delete(projectId, "tester");
    em.clear();

    Number matching = (Number) em.createNativeQuery(
            "SELECT count(*) FROM task t JOIN project p ON p.id = t.project_id " +
            "WHERE p.id = :id AND t.deleted_at = p.deleted_at")
            .setParameter("id", projectId).getSingleResult();
    assertThat(matching.intValue()).isEqualTo(3);
}
```

**Test 2: a task deleted earlier keeps its own timestamp.** Same setup, but call `taskService.delete(projectId, firstTaskId, "tester")` and `projectRepository.flush()` before deleting the project. Then the same query should return **2**, not 3.

**Test 3: the deleted project's tasks are hidden.** After the delete, `taskService.list(projectId)` should throw `ResourceNotFoundException`, and `taskRepository.findAllByProjectIdOrderByCreatedAtAsc(projectId)` should be empty.

**Test 4: trap 5, the broken half-delete.** This simulates what would happen **without** the cascade.

```java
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
```

The task loads fine, but touching its project fails, because the project is hidden. I used `RuntimeException` because I'm not certain of the exact type Hibernate throws here. After you run it, read the failure message in the console and tell me which class it was. If the test **fails** (no exception), tell me that too, because it means our assumption about the lazy loading is wrong.

### Step 8: Test in Postman

| Test                                                               | Expected     |
| :----------------------------------------------------------------- | :----------- |
| Create project "P1", then POST 3 tasks to /api/projects/{id}/tasks | 201 each     |
| GET /api/projects/{id}/tasks                                       | 200, 3 tasks |
| DELETE one task (`X-User: alice`)                                  | 204          |
| GET the tasks again                                                | 2 tasks      |
| DELETE the same task again                                         | 404          |
| DELETE the task using a different project's id in the path         | 404          |
| DELETE /api/projects/{id} (`X-User: alice`)                        | 204          |
| GET /api/projects/{id}/tasks                                       | 404          |
| POST a task to the deleted project                                 | 404          |

Then in psql (use an interactive session, or double quotes):

```sql
SELECT t.title, t.deleted_at, t.deleted_by, p.deleted_at AS project_deleted_at
FROM task t JOIN project p ON p.id = t.project_id;
```

- The two tasks that were active when you deleted the project should have a `deleted_at` **identical** to the project's.
- The task you deleted earlier has an **earlier** timestamp.
- All three rows still exist.

In the console log, the project delete should show an `update project` and one `update task ... where t.project_id=? and t.deleted_at is null`. You should **not** see one update per task.

### Interview points

- **Why one UPDATE and not `CascadeType.REMOVE`?** Cascade loads everything into memory. One statement stays fast for any number of children. For very large children sets you would batch it, for example 1,000 rows at a time.
- **Why the same timestamp?** It records "these rows were deleted together", so restore can bring back exactly those and nothing else. A `deleted_batch_id` would say the same thing more explicitly.
- **Why `@Transactional` here?** Both updates are quick, and they must succeed or fail together. A half-deleted project is the corrupt state we're avoiding.
- **What goes wrong without the cascade?** Trap 5: active children of a hidden parent, which can fail to load.