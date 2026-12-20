## Checkpoint 4: The traps

**Recap:** In Checkpoint 3, `@SQLRestriction` made deleted projects invisible to every query Hibernate generates. `DELETE /api/projects/{id}` now sets `deleted_at` and `deleted_by` through `Project.softDelete(...)`, and `@SQLDelete` is the backstop. A second delete gives 404, and a deleted name can be reused.

**What we'll do**

Soft delete looks finished, but it breaks in a few places that a tutorial never shows you. We'll write small tests that demonstrate the first two traps, and talk through the rest. This is also our first test class, so we get the test setup out of the way before Checkpoint 8.

| #   | Trap                    | What goes wrong                                                                         | Fix                                                          | Do we build it now?                 |
| :-- | :---------------------- | :-------------------------------------------------------------------------------------- | :----------------------------------------------------------- | :---------------------------------- |
| 1   | Unique names            | A normal unique index counts deleted rows, so a deleted name can't be reused            | Partial unique index (done in Checkpoint 1)                  | Yes, test                           |
| 2   | Native queries          | `@SQLRestriction` only works on SQL that Hibernate writes. Raw SQL returns deleted rows | Write `AND deleted_at IS NULL` by hand in every native query | Yes, test                           |
| 3   | Bulk updates            | An `UPDATE`/`DELETE` query skips the normal load-modify-save flow                       | State the condition explicitly                               | Explained now, used in Checkpoint 5 |
| 4   | Check-then-insert       | A uniqueness check in Java can disagree with, or race against, the database             | The index is the source of truth                             | Explained                           |
| 5   | Relationships           | A `Task` pointing at a deleted `Project` can fail to load                               | Delete children together with the parent                     | Checkpoint 5                        |
| 6   | Support and admin views | Someone needs to see deleted rows                                                       | A separate, clearly named read path                          | Checkpoint 6                        |

### Design decisions

1. **The database must enforce the rule that matters.** Traps 1 and 4 are the same lesson: Java code checks are for friendly messages, the index is the guarantee.
2. **Fail safe.** Our default hides deleted rows, so a developer who forgets something gets "deleted data stays hidden". Trap 2 is the one place this default does not protect us, so it needs a test.
3. **Use real Postgres in tests.** H2 doesn't support partial indexes the same way, so an H2 test would pass while production fails. Our test uses the Postgres from `docker-compose`.

### Step 1: The test class

The Initializr project already has `spring-boot-starter-test`. Create `src/test/java/com/meet/softdelete/SoftDeleteTrapsTest.java`:

```java
@SpringBootTest
@Transactional
class SoftDeleteTrapsTest {

    @Autowired private ProjectService projectService;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private EntityManager em;
}
```

- `@SpringBootTest` starts the real application against your real database.
- `@Transactional` on a test class makes Spring **roll back** at the end of each test. Nothing stays in your database, so the tests don't pollute your manual Postman data.
- The imports to check: `@Transactional` is `org.springframework.transaction.annotation.Transactional`, and `EntityManager` is `jakarta.persistence.EntityManager`.
- Postgres must be running: `docker compose up -d`. You don't need the app running.

### Step 2: Trap 1, the name can be reused

Add inside the class:

```java
@Test
void nameCanBeReusedAfterDelete() {
    String name = "trap-" + UUID.randomUUID();      // unique, so old manual data can't interfere

    ProjectResponse first = projectService.create(name);
    projectRepository.flush();                      // send the INSERT now
    projectService.delete(first.id(), "tester");
    projectRepository.flush();                      // send the UPDATE now

    projectService.create(name);
    projectRepository.flush();                      // would throw if the index blocked it
}

@Test
void activeDuplicateIsStillBlocked() {
    String name = "trap-" + UUID.randomUUID();
    projectService.create(name);
    projectRepository.flush();

    assertThrows(DataIntegrityViolationException.class, () -> {
        projectService.create(name);
        projectRepository.flush();
    });
}
```

Why the `flush()` calls: Hibernate collects changes and sends them to the database later. Within one flush it also runs all INSERTs before UPDATEs. Without the flushes in the first test, the new INSERT would run **before** the delete's UPDATE and the index would reject it, for the wrong reason. `projectRepository.flush()` is used instead of `em.flush()` so that Spring translates the database error into `DataIntegrityViolationException`. A plain `em.flush()` throws a different, lower-level exception.

### Step 3: Trap 2, the native query leak

```java
@Test
void nativeQueryLeaksDeletedRowsUnlessConditionIsWrittenByHand() {
    String name = "trap-" + UUID.randomUUID();
    ProjectResponse created = projectService.create(name);
    projectRepository.flush();
    projectService.delete(created.id(), "tester");
    projectRepository.flush();
    em.clear();                                     // forget cached objects, so we really query the DB

    // Hibernate-generated query: restriction applied
    assertThat(projectRepository.findById(created.id())).isEmpty();

    // Native query: sent exactly as written, restriction NOT applied
    List<?> leaked = em.createNativeQuery(
                    "SELECT * FROM project WHERE id = :id", Project.class)
            .setParameter("id", created.id())
            .getResultList();
    assertThat(leaked).hasSize(1);                  // THE TRAP: the deleted row came back

    // The fix: write the condition yourself
    List<?> fixed = em.createNativeQuery(
                    "SELECT * FROM project WHERE id = :id AND deleted_at IS NULL", Project.class)
            .setParameter("id", created.id())
            .getResultList();
    assertThat(fixed).isEmpty();
}
```

The `assertThat(leaked).hasSize(1)` line is a test that **passes while showing a bug**. That's on purpose: it documents the trap. Imports: `assertThat` from AssertJ (`org.assertj.core.api.Assertions.assertThat`), `assertThrows` from `org.junit.jupiter.api.Assertions`.

### Step 4: Run the tests

Run `./mvnw test`, or run the class from IntelliJ. All three should pass.

| Test                                                           | Expected                        |
| :------------------------------------------------------------- | :------------------------------ |
| `nameCanBeReusedAfterDelete`                                   | Green                           |
| `activeDuplicateIsStillBlocked`                                | Green                           |
| `nativeQuery...`                                               | Green, meaning the leak is real |
| psql: `SELECT count(*) FROM project WHERE name LIKE 'trap-%';` | 0 (rolled back)                 |

**Break it on purpose (1 minute, worth doing).** In psql, temporarily replace the partial index with a normal one, and run the first test again:

```sql
DROP INDEX uq_project_name_active;
CREATE UNIQUE INDEX uq_project_name_active ON project (lower(name));
```

`nameCanBeReusedAfterDelete` should now **fail**. That proves the test really checks the index. Then restore the original:

```sql
DROP INDEX uq_project_name_active;
CREATE UNIQUE INDEX uq_project_name_active ON project (lower(name)) WHERE deleted_at IS NULL;
```

(Doing this by hand changes the schema outside Flyway. That's acceptable for a local experiment, and it's exactly why production never allows it. If you'd rather not touch it, skip this step.)

### The other traps, explained

**Trap 3: bulk updates.** A query like `UPDATE Task t SET ... WHERE ...` runs directly in the database and skips the normal "load the entity, change it, save it" flow. Whether Hibernate adds `@SQLRestriction` to such statements has differed between versions. So the rule is: **never rely on it, write the condition in the query.** In Checkpoint 5 the cascade will look like `... WHERE t.project.id = :projectId AND t.deletedAt IS NULL`.

**Trap 4: check-then-insert.** Spring Data lets you write `existsByName(...)`, and it respects the restriction, so it would answer "no" for a name that only a deleted row has. That sounds right, but using it as the uniqueness check is a race: two requests both get "no" and both insert. The index is the real guard. In `ProjectService.create` we don't check, we insert and let `DataIntegrityViolationException` become a 409. Keep it that way.

**Trap 5: relationships.** When `Task` has a link to `Project` and the project is deleted, loading that task can fail with `EntityNotFoundException`, because Hibernate tries to fetch a project that the restriction hides. That's the reason a parent delete must also hide its children, which is Checkpoint 5. We'll test it there.

**Trap 6: someone needs to see deleted rows.** We need a trash list and a restore. We'll add them as a separate, clearly named read path in Checkpoint 6. We will not add a "show deleted" switch on the normal reads.

### Interview points

- **"Soft delete is just a boolean" is the beginner answer.** The strong answer is: the filter must be in one place, uniqueness needs a partial index, and raw SQL, reports and joins bypass the filter.
- **How to keep native queries safe.** Review rule: every native query on a soft-deletable table includes `deleted_at IS NULL`, unless its name says it is for deleted rows (like `findDeleted...`). A stricter version is a test that scans the repositories and fails if a native query forgets it. We can add that in Checkpoint 8 if time allows.
- **The stricter alternative is a database view or row-level security.** They protect every reader, including BI tools. Say it, and that you chose the entity approach for simplicity.
- **Test against the real database.** An H2 test would pass while Postgres production fails. That is a point worth saying out loud.