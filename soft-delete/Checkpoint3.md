## Checkpoint 3: Soft delete itself

**Recap:**
- **Checkpoint 1:** the `project` and `task` tables and the partial unique index, created by Flyway.
- **Checkpoint 2:** `SoftDeletable` (with `deletedAt` and `deletedBy`, both `null` for an active row), the `Project` entity, and create/get/list/rename through `ProjectController` → `ProjectService` → `ProjectRepository`, with errors from `GlobalExceptionHandler`.

I haven't seen your Checkpoint 2 test results. If anything in that table failed, tell me before building on it.

**What we'll do**
1. Make a project's delete mark the row instead of removing it.
2. Make every normal read hide deleted rows, without writing `deleted_at IS NULL` in any query.
3. Add `DELETE /api/projects/{id}`.
4. Turn on SQL logging and watch what Hibernate sends.

### Design decisions

1. **Two annotations, two different jobs.**
   - `@SQLRestriction("deleted_at IS NULL")` adds that condition to the SQL Hibernate generates for `Project`: `findById`, `findAll`, derived queries, and JPQL. This is what makes deleted rows invisible.
   - `@SQLDelete(...)` changes what `repository.delete(...)` does. Instead of `DELETE FROM project`, Hibernate runs your UPDATE. It's a **safety net**: if anyone calls `delete()`, the row is still not lost.
2. **The service sets who deleted it and when, not the annotation.** `@SQLDelete` can't receive the user name, so we do the real delete in Java: load the project, call `softDelete(user, now)`, and let Hibernate write the UPDATE (dirty checking, as in `rename`). `@SQLDelete` stays as a backstop that fills in `deleted_at` only.
3. **Why not Hibernate's newer `@SoftDelete` annotation?** It's less code, but it has nowhere to store `deleted_by`. We need the audit data, so we use the two older annotations. If audit weren't required, `@SoftDelete` would be the simpler answer. Be ready to say you know both.
4. **Application filter versus a database view.** The other design is to hide deleted rows in a view (`active_project`) and let the app read only the view. That protects every code path, including raw SQL. It costs a view per table and makes writes more awkward. We use the entity annotation, and you can name the view as the stricter option.
5. **Deleting twice gives 404 the second time.** After the first delete the API treats the project as non-existent, so `findById` finds nothing. That is consistent with GET. The alternative is to return 204 again ("idempotent"). Either is defensible, so pick one and be ready to defend it.

### Step 1: A delete method on the base class

In `SoftDeletable`, add:

```java
public void softDelete(String by, Instant at) {
    this.deletedBy = by;
    this.deletedAt = at;
}
```

Because the fields are private with no setters, this is the only way to mark something as deleted. That keeps `deletedBy` and `deletedAt` from being set one without the other.

### Step 2: The two annotations on `Project`

Add them above the class in `Project`:

```java
@Entity
@Table(name = "project")
@SQLDelete(sql = "UPDATE project SET deleted_at = now() WHERE id = ?")
@SQLRestriction("deleted_at IS NULL")
public class Project extends SoftDeletable {
```

Both are `org.hibernate.annotations.*`. Make sure it's `@SQLRestriction`. The older `@Where` is deprecated, and you'll see it in old tutorials.

### Step 3: The service method

Add to `ProjectService`:

```java
@Transactional
public void delete(UUID id, String deletedBy) {
    if (deletedBy == null || deletedBy.isBlank()) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "X-User header is required");
    }
    Project project = findOrThrow(id);
    project.softDelete(deletedBy.trim(), clock.instant());
}
```

- `findOrThrow` uses `findById`, so `@SQLRestriction` applies. An already-deleted project is not found, which gives 404.
- No `save()` call, same as `rename`. Hibernate sees the changed fields and writes the UPDATE at commit.
- The blank check is there because a Spring header that is present but empty (`X-User:`) would pass `@RequestHeader` and write an empty string as the auditor, which makes the audit data worthless. `ResponseStatusException` is `org.springframework.web.server.ResponseStatusException`. The handler you extended already turns it into a `ProblemDetail`.

### Step 4: The endpoint

Add to `ProjectController`:

```java
@DeleteMapping("/{id}")
public ResponseEntity<Void> delete(@PathVariable UUID id,
                                   @RequestHeader("X-User") String user) {
    projectService.delete(id, user);
    return ResponseEntity.noContent().build();
}
```

204 means "done, nothing to return". A missing `X-User` header gives a 400 automatically.

**Caveat:** `X-User` is **not** real authentication. Anyone can send any name, so it's a stand-in for the logged-in user. In production it comes from the verified identity (as `Principal` did in file-upload Checkpoint 7), never from a header or body the client controls. Say this in the interview.

### Step 5: Turn on SQL logging

Add to `application.properties`:

```properties
spring.jpa.show-sql=true
```

Hibernate then prints each SQL statement to the console. Remove it again when we're done learning.

### Step 6: Test

Use Postman for the HTTP calls. Run any psql command with the statement in **double** quotes, or from an interactive psql session (the single-quote problem you hit earlier).

| Test                                                      | Expected                                                                                            |
| :-------------------------------------------------------- | :-------------------------------------------------------------------------------------------------- |
| Create "Alpha", copy the id                               | 201                                                                                                 |
| DELETE /api/projects/{id} with header `X-User: alice`     | 204                                                                                                 |
| GET /api/projects/{id}                                    | 404                                                                                                 |
| GET /api/projects                                         | The deleted one is missing                                                                          |
| DELETE the same id again                                  | 404                                                                                                 |
| DELETE with no `X-User` header                            | 400                                                                                                 |
| DELETE with `X-User:` (empty value)                       | 400                                                                                                 |
| psql: `SELECT name, deleted_at, deleted_by FROM project;` | The "Alpha" row still exists, with `deleted_at` set and `deleted_by = alice`                        |
| Create "Alpha" again                                      | **201** (before soft delete, the partial index would have blocked it if it had been a normal index) |

In the console, check three things:
- The `select ... from project ...` statements end with `... where p1_0.deleted_at is null`. You never wrote that, and it's the reason for `@SQLRestriction`.
- After the DELETE, there's an `update project set ... deleted_at=?, deleted_by=? ... where id=?`, not a `delete from`.
- The `where id=?` update has no `deleted_at is null` condition. That is normal. It updates by id.

### Optional experiment (2 minutes)

This shows what the safety net does. In `ProjectService.delete`, temporarily replace the last line with:

```java
projectRepository.delete(project);
```

Delete a project and look at the log. The SQL is your `@SQLDelete` statement: `deleted_at` is set to `now()`, but `deleted_by` stays `null`. That is the point: the row is protected from real deletion, but only the explicit version records who did it. **Put the original line back afterwards.**

One detail for later: `now()` in Postgres returns the time the *transaction* started, not the time of the call. That means every `now()` in one transaction gives the same value, which will be useful in Checkpoint 5.

### Interview points

- **Two annotations, one place.** Hiding and deleting are defined once on the entity. No service or query has to remember a filter. If a developer forgets, the default is still safe.
- **Safety net.** `@SQLDelete` means even a careless `repository.delete()` can't destroy data.
- **Limits of the filter.** It only covers SQL that Hibernate generates. Native queries ignore it. That's the first trap in Checkpoint 4, and we'll prove it with a failing test.