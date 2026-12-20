## Checkpoint 2: Project CRUD with a soft-delete base class

**Recap:** In Checkpoint 1 we generated the project and the package layout, started Postgres, and wrote `V1__init.sql`. Flyway created the `project` and `task` tables and the partial unique index `uq_project_name_active`. There is no Java code yet except the generated main class.

**What we'll do**
1. Create `SoftDeletable`, a base class that holds `deletedAt` and `deletedBy`.
2. Create the `Project` entity and its repository.
3. Add a service and a controller for create, get, list and rename.
4. Add a global error handler (404, 409, 400).

There's still **no delete** in this checkpoint. Delete is Checkpoint 3. First we build the normal app, so we can see what changes when we add soft delete.

### Design decisions

1. **A base class for the delete columns.** `deletedAt` and `deletedBy` will be on every soft-deletable table (`Project` now, `Task` in Checkpoint 5). Writing them once means every entity behaves the same. In the interview, say that's how you stop different teams from inventing different versions.
2. **`Instant` and a `Clock`.** `Instant` is a UTC moment, so there are no time-zone bugs. We don't call `Instant.now()` in the code. We inject a `Clock` bean and call `clock.instant()`. In tests, you can swap in a fixed clock, which makes the Checkpoint 7 purge job testable without waiting.
3. **We set `createdAt` and `updatedAt` ourselves.** Hibernate has `@CreationTimestamp`, but it uses the system clock, and we want the injectable one.
4. **The database decides uniqueness.** We won't write "does this name exist?" in Java. We insert, and if the partial index rejects it, we turn that error into a 409. That's the race-free approach from question 7 in `Questions.md`.

### Step 1: The base class

Create `model/SoftDeletable.java`:

```java
@MappedSuperclass
public abstract class SoftDeletable {

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "deleted_by", length = 100)
    private String deletedBy;

    public Instant getDeletedAt() { return deletedAt; }
    public String getDeletedBy() { return deletedBy; }
}
```

- `@MappedSuperclass` means "this class has no table of its own, but its fields become columns in each subclass's table".
- `null` in `deletedAt` means active. There are no setters now, because nothing deletes yet. In Checkpoint 3 we add a method for it, so the class controls how it changes.
- Imports are `jakarta.persistence.*`, not `javax`.

### Step 2: The entity

Create `model/Project.java`:

```java
@Entity
@Table(name = "project")
public class Project extends SoftDeletable {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Project() { }   // required by JPA

    public Project(String name, Instant now) {
        this.name = name;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void rename(String newName, Instant now) {
        this.name = newName;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public String getName() { return name; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
```

- The constructor and `rename` are the only ways to change the fields, so `createdAt` and `updatedAt` can't be forgotten.
- Recall `ddl-auto=validate`. If a column name or type here doesn't match `V1__init.sql`, the app won't start and tells you which one. That's a safety check doing its job. Spring's default naming turns `createdAt` into `created_at` anyway, but I wrote the names out so the link to the SQL is visible.

### Step 3: Repository and Clock

Create `repository/ProjectRepository.java`:

```java
public interface ProjectRepository extends JpaRepository<Project, UUID> {

    List<Project> findAllByOrderByCreatedAtAsc();
}
```

Spring Data builds the query from the method name.

Create `config/ClockConfig.java`:

```java
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
```

### Step 4: Request and response objects

Create `controller/dto/ProjectRequest.java` and `ProjectResponse.java`:

```java
public record ProjectRequest(
        @NotBlank @Size(max = 100) String name) {}

public record ProjectResponse(UUID id, String name, Instant createdAt, Instant updatedAt) {}
```

We don't return the entity directly. The response is a separate type, so we control what the API shows. For example, we don't expose `deletedBy` on normal reads. The annotations are `jakarta.validation.constraints`. `@Size(max = 100)` matches the `VARCHAR(100)` column, so a 150-character name gives a clean 400 instead of a database error.

### Step 5: The exception and the handler

Create `exception/ResourceNotFoundException.java`:

```java
public class ResourceNotFoundException extends RuntimeException {
    public ResourceNotFoundException(String message) { super(message); }
}
```

Create `exception/GlobalExceptionHandler.java`:

```java
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ResourceNotFoundException.class)
    public ProblemDetail handleNotFound(ResourceNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleConflict(DataIntegrityViolationException ex) {
        log.warn("Data integrity violation", ex);
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Request conflicts with existing data (for example, the name is already in use)");
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unexpected error", ex);
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
    }
}
```

This is the same pattern as the file-upload project:
- Extending `ResponseEntityExceptionHandler` gives us a 400 for a failed `@Valid` check, a malformed UUID in the path, or bad JSON, all as `ProblemDetail`.
- `DataIntegrityViolationException` is what Spring throws when the partial index rejects an insert. We map it to 409.
- The catch-all logs the real error and tells the client nothing about internals.

**Honest limitation:** this 409 is coarse. A NOT NULL or foreign-key violation also gets mapped to 409. For now, only the unique index can realistically trigger it. We can look at the constraint name later if we need more precise messages.

### Step 6: The service

Create `service/ProjectService.java`:

```java
@Service
public class ProjectService {

    private final ProjectRepository projectRepository;
    private final Clock clock;

    public ProjectService(ProjectRepository projectRepository, Clock clock) {
        this.projectRepository = projectRepository;
        this.clock = clock;
    }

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
        return projectRepository.findAllByOrderByCreatedAtAsc().stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public ProjectResponse rename(UUID id, String newName) {
        Project project = findOrThrow(id);
        project.rename(newName.trim(), clock.instant());
        return toResponse(project);
    }

    private Project findOrThrow(UUID id) {
        return projectRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Project not found: " + id));
    }

    private ProjectResponse toResponse(Project p) {
        return new ProjectResponse(p.getId(), p.getName(), p.getCreatedAt(), p.getUpdatedAt());
    }
}
```

Notes:
- `@Transactional` here is `org.springframework.transaction.annotation.Transactional`. These methods are short database work, so a transaction is fine. (In file-upload we avoided it because the transaction would have wrapped a slow file upload.)
- `rename` has no `save()` call. The entity is loaded inside a transaction, so Hibernate notices the change ("dirty checking") and writes the UPDATE at commit. This matters because soft delete in Checkpoint 3 uses exactly the same trick.
- Because the insert and update happen at commit, a duplicate name throws **when the method returns**, not inside it. That's fine: the exception still travels up to `GlobalExceptionHandler`. It is why we handle the error there and not with a try/catch in the service.
- `trim()` makes `"Alpha "` and `"Alpha"` the same name.

### Step 7: The controller

Create `controller/ProjectController.java`:

```java
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private final ProjectService projectService;

    public ProjectController(ProjectService projectService) {
        this.projectService = projectService;
    }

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
}
```

`@Valid` runs the checks from `ProjectRequest`. A failed check never reaches the service.

### Step 8: Test in Postman

Run the app. Use `Content-Type: application/json`, and body `{ "name": "Alpha" }` for the POSTs.

| Test                                                   | Expected                                |
| :----------------------------------------------------- | :-------------------------------------- |
| POST /api/projects with "Alpha"                        | 201 with an `id`                        |
| GET /api/projects/{id}                                 | 200                                     |
| GET /api/projects                                      | 200, list with Alpha                    |
| POST "Alpha" again                                     | 409 JSON body                           |
| POST "alpha"                                           | 409 (the index uses `lower(name)`)      |
| POST with `{ "name": "" }`                             | 400                                     |
| POST with a 150-character name                         | 400                                     |
| PUT /api/projects/{id} to "Beta"                       | 200, `updatedAt` newer than `createdAt` |
| Create "Gamma", rename it to "Beta"                    | 409                                     |
| GET /api/projects/00000000-0000-0000-0000-000000000000 | 404                                     |
| GET /api/projects/hello                                | 400                                     |

If the app fails to start with a "schema-validation" message, a field in `Project` doesn't match `V1__init.sql`. The message names the column. Paste it here and we'll fix it.

### Interview points for this checkpoint

- **Why a timestamp and not a boolean `deleted` flag?** A timestamp tells you *when* it was deleted, which the retention job needs, and which restore needs to match a cascade (Checkpoints 5 and 7). A boolean can't answer that, and a boolean plus a timestamp can disagree with each other.
- **Why a base class?** The delete behaviour is written once. Every new entity extends it and gets the same columns and, from Checkpoint 3, the same behaviour.
- **Why not check "name exists" in Java?** Two simultaneous requests can both pass the check. The database index can't be raced, so we insert and translate the error.

Tell me when the table above passes, or paste any error. Then we'll start Checkpoint 3, the actual soft delete.