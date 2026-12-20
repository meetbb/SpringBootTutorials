## Checkpoint 6: Trash list and restore

**Recap:**
- **Checkpoint 3:** `@SQLRestriction` hides deleted projects and tasks from every Hibernate-generated query.
- **Checkpoint 5:** deleting a project also soft-deletes its tasks. Both get the **same `deleted_at` value**, and tasks you deleted earlier keep their own, older timestamp.
- **Last fix:** the task bulk update is now plain native SQL with no join. I can see your `TaskRepository` already has it.

**What we'll do**
1. `GET /api/trash/projects`: list deleted projects, with who deleted them and when.
2. `POST /api/trash/projects/{id}/restore`: bring a project back with the tasks that were deleted together with it, and **not** the task someone deleted separately before.
3. Return 409 if restoring would clash with a name that has since been reused.

### Design decisions

1. **We bypass the filter on purpose, and visibly.** `@SQLRestriction` can't be switched off for one query. So the trash queries are **native queries in separate, clearly named methods** (`findAllDeleted`, `restoreWithProject`). Anyone reading the code sees "this one is meant to see deleted rows".
   Hibernate has a toggleable `@Filter` for this. We avoid it because it fails the wrong way round: if someone forgets to enable it, deleted rows leak. Our approach hides deleted data by default, so a mistake fails safe.
2. **Restore is plain SQL, not "load, change, save".** The restriction hides the project from `findById`, so we can't load it. Two UPDATE statements do the work.
3. **Order matters: tasks first, then project.** The task restore needs to read the project's `deleted_at` to know which tasks went with it. After the project is restored that value is gone.
   The comparison happens **inside the database** (a subquery), so we never read the timestamp into Java. That avoids precision and type-mapping surprises.
4. **All or nothing.** Both statements run in one `@Transactional` method. If the project update hits the unique index, the whole thing, including the tasks, rolls back.
5. **No pre-check for name conflicts.** We don't write "does an active project with this name exist?". As in question 7 in `Questions.md`, the partial index is the real guard. We try the update, and translate `DataIntegrityViolationException` into 409 (the handler already exists).
6. **Restoring something that isn't in the trash gives 404.** The project UPDATE has `AND deleted_at IS NOT NULL`, so an active or missing project matches 0 rows. That's the same decision as the second delete in Checkpoint 3.
7. **Who may see the trash?** In a real system this is owner-only or admin-only. We have no auth, so say that in the interview, and that non-owners would get a 404 rather than a 403 (the same lesson as file-upload Checkpoint 7).

### Step 1: Project repository, two new methods

In `ProjectRepository`, add:

```java
// Intentionally ignores @SQLRestriction: this is the trash view.
@Query(value = "SELECT * FROM project WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC",
       nativeQuery = true)
List<Project> findAllDeleted();

// Intentionally ignores @SQLRestriction: the project is hidden, so we can't load it.
@Modifying(flushAutomatically = true, clearAutomatically = true)
@Query(value = "UPDATE project SET deleted_at = NULL, deleted_by = NULL, updated_at = :now " +
               "WHERE id = :id AND deleted_at IS NOT NULL",
       nativeQuery = true)
int restoreById(@Param("id") UUID id, @Param("now") Instant now);
```

- `findAllDeleted` returns `Project` objects because the native query selects all the columns of the table. `getDeletedAt()` and `getDeletedBy()` come from `SoftDeletable`, which we wrote in Checkpoint 2.
- `restoreById` returns the number of rows changed: 1 means restored, 0 means "not in the trash".
- We also update `updated_at`, because restoring is a change to the row.

### Step 2: Task repository, restore method

In `TaskRepository`, add:

```java
// Restores only the tasks that were deleted together with the project:
// their deleted_at equals the project's deleted_at.
@Modifying(flushAutomatically = true, clearAutomatically = true)
@Query(value = "UPDATE task SET deleted_at = NULL, deleted_by = NULL " +
               "WHERE project_id = :projectId " +
               "AND deleted_at = (SELECT p.deleted_at FROM project p " +
               "                  WHERE p.id = :projectId AND p.deleted_at IS NOT NULL)",
       nativeQuery = true)
int restoreByProject(@Param("projectId") UUID projectId);
```

Read the `WHERE` carefully:
- If the project is **not** deleted (or doesn't exist), the subquery returns `NULL`. In SQL, `deleted_at = NULL` is never true, so **no task changes**. That's a safe default.
- If the project is deleted, only tasks with the **identical** timestamp are restored. A task you deleted on Monday has a different timestamp, so it stays deleted.
- Since the comparison is `deleted_at = ...`, an already-active task (`NULL`) never matches either.

### Step 3: The response object

In `controller/dto/`:

```java
public record TrashedProjectResponse(UUID id, String name, Instant deletedAt, String deletedBy) {}
```

### Step 4: Service methods

In `ProjectService`, add:

```java
@Transactional(readOnly = true)
public List<TrashedProjectResponse> listTrash() {
    return projectRepository.findAllDeleted().stream()
            .map(p -> new TrashedProjectResponse(p.getId(), p.getName(), p.getDeletedAt(), p.getDeletedBy()))
            .toList();
}

@Transactional
public ProjectResponse restore(UUID id) {
    taskRepository.restoreByProject(id);                 // 1. tasks first: needs the project's deleted_at
    int restored = projectRepository.restoreById(id, clock.instant());   // 2. then the project
    if (restored == 0) {
        throw new ResourceNotFoundException("Project not found in trash: " + id);
    }
    return toResponse(findOrThrow(id));                   // visible again, so the normal lookup works
}
```

- If the project update throws because the name is taken, the exception leaves the method and the transaction rolls back, **including the task restore from line 1**.
- If `restored == 0`, the project wasn't in the trash. Nothing was changed by step 1 either (see the `NULL` note above), so throwing is clean.
- `findOrThrow` at the end works only because the project is now active again.

### Step 5: The trash controller

Create `controller/TrashController.java`:

```java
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
```

I used `@RequiredArgsConstructor` to match the rest of your project.

### Step 6: Tests

Create `SoftDeleteRestoreTest` in your test package, with the same setup as the other test classes (`@SpringBootTest`, `@Transactional`, autowire `ProjectService`, `TaskService`, `ProjectRepository`, `EntityManager`).

**Test 1: restore brings back only what was deleted with the project.**

```java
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
```

**Test 2: restore conflicts when the name was reused.**

```java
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
```

**Test 3:** restoring an **active** project throws `ResourceNotFoundException`.

**Test 4:** after a delete, `projectService.listTrash()` contains the project id, with `deletedBy` equal to `"tester"`.

In test 2, the failed statement leaves the test's transaction unusable, which is fine because nothing runs after the `assertThrows`.

### Step 7: Test in Postman

| Test                                                                                                  | Expected                                                        |
| :---------------------------------------------------------------------------------------------------- | :-------------------------------------------------------------- |
| Create project "P1" with 3 tasks. Delete task 1 (`X-User: alice`). Delete the project (`X-User: bob`) | 204 each                                                        |
| GET /api/trash/projects                                                                               | 200, "P1" with `deletedBy: bob` and `deletedAt`                 |
| GET /api/projects                                                                                     | P1 is not listed                                                |
| POST /api/trash/projects/{id}/restore                                                                 | 200, P1's JSON                                                  |
| GET /api/projects/{id}/tasks                                                                          | **2** tasks (tasks 2 and 3). Task 1 is still deleted            |
| GET /api/trash/projects                                                                               | P1 is gone from the trash                                       |
| Restore P1 again                                                                                      | 404                                                             |
| Restore a random UUID                                                                                 | 404                                                             |
| Delete "Alpha". Create a new "Alpha". Restore the old one                                             | 409                                                             |
| After that 409, check psql: `SELECT name, deleted_at FROM project WHERE lower(name)='alpha';`         | The old row is **still deleted**, and nothing partially changed |

For the psql checks, use an interactive session or double quotes around the SQL, as before.

### Interview points

- **Soft delete needs a way back, and the way back is a separate path.** The normal reads stay clean and safe. Trash and restore are explicit, named, and in their own controller, so they can be put behind admin-only access later.
- **Restore is the reason for the shared timestamp.** "I restore exactly what was deleted in the same action" is a much better answer than "I restore all children".
- **Conflicts are the database's job.** I don't check "is the name free?" in Java. I try the restore, and the partial index decides. That is correct under concurrency, and the transaction rolls back everything.
- **What if the conflict is common?** The caller might want to rename on restore. That would be an optional body field, and you can offer it as a stretch goal.
- **Alternative to the timestamp match:** a `deleted_batch_id`, as discussed in Checkpoint 5.