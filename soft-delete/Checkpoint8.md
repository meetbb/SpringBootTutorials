## Checkpoint 8: Integration tests

**Recap:** Checkpoints 1 to 7 are built. Soft delete, the traps, cascade, trash and restore, and the purge job all work, and the suite is at 15 passing tests. Those tests call the services and repositories directly.

**What we'll do**
1. Check what is already covered, and what the map still promises.
2. Add an **HTTP-level** test class that exercises the real endpoints, with real commits.
3. Add a **guard test** that fails if someone writes a native query that forgets `deleted_at`.
4. Prove the tests can fail.

### What's covered, and what isn't

| Behaviour we promised                                                               | Where it's tested                                                                       |
| :---------------------------------------------------------------------------------- | :-------------------------------------------------------------------------------------- |
| Delete, then reuse the name                                                         | `SoftDeleteTrapsTest.nameCanBeReusedAfterDelete` ✓                                      |
| Active duplicate still blocked                                                      | `activeDuplicateIsStillBlocked` ✓                                                       |
| Cascade uses one timestamp                                                          | `SoftDeleteCascadeTest` ✓                                                               |
| Restore brings back only what was deleted with the project                          | `SoftDeleteRestoreTest` ✓                                                               |
| Restore conflict, trash list                                                        | `SoftDeleteRestoreTest` ✓                                                               |
| Purge order, active rows safe, batching, inconsistent data                          | `SoftDeletePurgeTest` ✓                                                                 |
| **Deleted project is hidden at the HTTP level** (GET, list, tasks endpoint)         | **Missing**                                                                             |
| **Status codes and header rules** (204, 404 on second delete, 400 without `X-User`) | **Missing**                                                                             |
| **Native query that forgets `deleted_at` fails a test**                             | **Missing**. Our trap test only *demonstrates* the leak; it can't catch a new bad query |

### Design decisions

1. **Why the HTTP tests are not `@Transactional`.** Our other test classes roll back, which is convenient, but it hides one thing. In a rolled-back test, nothing is ever committed, so commit-time errors never happen. For example, `POST /api/projects` with a duplicate name would return 201, because the insert is only sent to the database at commit. To see the real 409, the request must really commit.
   So `SoftDeleteApiTest` commits for real and **cleans up after itself**: every project name starts with `api-test-`, and an `@AfterEach` deletes those rows by name.
2. **MockMvc, not a running server.** It sends requests through the real controllers, validation and exception handler without opening a port. Faster and simpler.
3. **Real Postgres.** As discussed in Checkpoint 4, H2 doesn't treat partial indexes the same way, so an H2 test could pass while production fails. Our tests use your docker-compose database. The more professional setup is **Testcontainers**, which starts a throwaway Postgres per test run and doesn't touch your dev data. We are not building it, to stay within the hour. Say so in the interview, with this reason: "tests share my dev database now, which is fine on a laptop and wrong in CI."
4. **The guard test is a heuristic, not a parser.** It checks that every native query in our repositories mentions `deleted_at`. A query could mention it in the wrong place and still pass. It catches the common mistake (forgetting entirely), and it doesn't replace code review.

### Step 1: The HTTP test class

Create `SoftDeleteApiTest.java` in your test package:

```java
@SpringBootTest
class SoftDeleteApiTest {

    private static final String PREFIX = "api-test-";

    @Autowired private WebApplicationContext context;
    @Autowired private JdbcTemplate jdbc;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM task WHERE project_id IN (SELECT id FROM project WHERE name LIKE ?)", PREFIX + "%");
        jdbc.update("DELETE FROM project WHERE name LIKE ?", PREFIX + "%");
    }

    // ---- helpers ----

    private String uniqueName() {
        return PREFIX + UUID.randomUUID();
    }

    private String createProject(String name) throws Exception {
        String body = mvc.perform(post("/api/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private void createTask(String projectId, String title) throws Exception {
        mvc.perform(post("/api/projects/{id}/tasks", projectId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\"}"))
                .andExpect(status().isCreated());
    }

    private void deleteProject(String projectId) throws Exception {
        mvc.perform(delete("/api/projects/{id}", projectId).header("X-User", "alice"))
                .andExpect(status().isNoContent());
    }
}
```

No `@Transactional`, as explained above. `JsonPath` is `com.jayway.jsonpath.JsonPath`. The static imports are the usual MockMvc ones: `MockMvcRequestBuilders.*` and `MockMvcResultMatchers.*`. If `JsonPath` isn't found by your IDE, tell me, because it means a dependency is missing.

Now the tests, inside the same class.

**Test 1: the full lifecycle over HTTP.**

```java
@Test
void deletedProjectIsHiddenEverywhereAndCanBeRestored() throws Exception {
    String id = createProject(uniqueName());
    createTask(id, "write tests");
    deleteProject(id);

    mvc.perform(get("/api/projects/{id}", id)).andExpect(status().isNotFound());
    mvc.perform(get("/api/projects")).andExpect(jsonPath("$[?(@.id == '" + id + "')]").isEmpty());
    mvc.perform(get("/api/projects/{id}/tasks", id)).andExpect(status().isNotFound());
    mvc.perform(get("/api/trash/projects"))
            .andExpect(jsonPath("$[?(@.id == '" + id + "')].deletedBy").value("alice"));

    mvc.perform(post("/api/trash/projects/{id}/restore", id)).andExpect(status().isOk());

    mvc.perform(get("/api/projects/{id}", id)).andExpect(status().isOk());
    mvc.perform(get("/api/projects/{id}/tasks", id))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1));
}
```

This is the map's "deleted project is not returned by GET, list, or the tasks endpoint" test.

**Test 2: delete rules.**

```java
@Test
void secondDeleteIsNotFound() throws Exception {
    String id = createProject(uniqueName());
    deleteProject(id);

    mvc.perform(delete("/api/projects/{id}", id).header("X-User", "alice"))
            .andExpect(status().isNotFound());
}

@Test
void deleteNeedsAUserHeader() throws Exception {
    String id = createProject(uniqueName());

    mvc.perform(delete("/api/projects/{id}", id)).andExpect(status().isBadRequest());
    mvc.perform(delete("/api/projects/{id}", id).header("X-User", " ")).andExpect(status().isBadRequest());

    mvc.perform(get("/api/projects/{id}", id)).andExpect(status().isOk());   // nothing was deleted
}
```

**Test 3: names, with real commits.**

```java
@Test
void duplicateNameIsConflictUntilTheFirstOneIsDeleted() throws Exception {
    String name = uniqueName();
    String firstId = createProject(name);

    mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"" + name + "\"}"))
            .andExpect(status().isConflict());

    deleteProject(firstId);
    createProject(name);                                // succeeds: the partial index ignores the deleted row
}

@Test
void restoreIsConflictWhenTheNameWasReused() throws Exception {
    String name = uniqueName();
    String oldId = createProject(name);
    deleteProject(oldId);
    createProject(name);

    mvc.perform(post("/api/trash/projects/{id}/restore", oldId)).andExpect(status().isConflict());

    mvc.perform(get("/api/trash/projects"))
            .andExpect(jsonPath("$[?(@.id == '" + oldId + "')]").isNotEmpty());   // still in the trash
}
```

The first one is the test that rollback-style tests can't do: the 409 only exists once the transaction really commits.

### Step 2: The native query guard

Create `NativeQueryGuardTest.java`:

```java
@SpringBootTest
class NativeQueryGuardTest {

    @Autowired private ApplicationContext context;

    @Test
    void everyNativeQueryMentionsDeletedAt() {
        List<String> offenders = new ArrayList<>();
        int scanned = 0;

        for (Object repository : context.getBeansOfType(Repository.class).values()) {
            for (Class<?> type : AopProxyUtils.proxiedUserInterfaces(repository)) {
                for (Method method : type.getDeclaredMethods()) {
                    Query query = method.getAnnotation(Query.class);
                    if (query != null && query.nativeQuery()) {
                        scanned++;
                        if (!query.value().toLowerCase().contains("deleted_at")) {
                            offenders.add(type.getSimpleName() + "." + method.getName());
                        }
                    }
                }
            }
        }

        assertThat(scanned).as("the guard must actually find native queries").isPositive();
        assertThat(offenders)
                .as("Native queries ignore @SQLRestriction. Each one must handle deleted_at explicitly")
                .isEmpty();
    }
}
```

- `Repository` is `org.springframework.data.repository.Repository`, `Query` is `org.springframework.data.jpa.repository.Query`, and `AopProxyUtils` is `org.springframework.aop.framework.AopProxyUtils`.
- The `scanned` check stops the test from passing for the wrong reason, for example if the lookup silently found nothing.
- Right now the six native queries (`findAllDeleted`, `restoreById`, `restoreByProject`, both `purgeBatch`, and `softDeleteByProject`) all contain `deleted_at`, so the test passes.
- I wrote this without running it, because I haven't touched your files. The proxy lookup is the part most likely to need a tweak. If the test reports `scanned = 0`, tell me and we'll adjust.

### Step 3: Run and break things on purpose

1. Make sure Postgres is up (`docker compose up -d`), then run `./mvnw test`. All the classes should pass.
2. **Break 1, to prove the guard works.** Add this to `TaskRepository`, run the guard test, and watch it fail naming `TaskRepository.findEverything`. Then delete the method.
   ```java
   @Query(value = "SELECT * FROM task", nativeQuery = true)
   List<Task> findEverything();
   ```
3. **Break 2, to prove the restore test has teeth.** In `restoreByProject`, remove the line `AND deleted_at = (SELECT ...)` and leave only `WHERE project_id = :projectId`. Run `SoftDeleteRestoreTest`. `restoreBringsBackOnlyTasksDeletedWithTheProject` should fail, because the separately deleted t1 now comes back. Then restore the original.
4. After a failed run, check that no `api-test-` rows were left behind:
   ```sql
   SELECT count(*) FROM project WHERE name LIKE 'api-test-%';
   ```
   It should be 0.

### Definition of done

| Item                                                                         | Proven by                                                              |
| :--------------------------------------------------------------------------- | :--------------------------------------------------------------------- |
| Delete hides a project and its tasks, with no filter written in service code | `deletedProjectIsHiddenEverywhereAndCanBeRestored`, plus the `SQL` log |
| Row remains, with `deleted_at` and `deleted_by`                              | Trash test (`deletedBy` = alice)                                       |
| A name can be reused after delete, and not duplicated while active           | `duplicateNameIsConflictUntilTheFirstOneIsDeleted`                     |
| Restore returns exactly what was deleted with the parent, 409 on conflict    | Restore tests, both levels                                             |
| Purge removes expired rows without FK errors                                 | `SoftDeletePurgeTest`                                                  |
| Traps are covered                                                            | Traps test, plus the new guard                                         |

### Clean-up before you present this

- Remove `spring.jpa.show-sql=true` from `application.properties`.
- Check `softdelete.retention-days=30` and the cron `0 0 3 * * *` are the real values, in case you changed them for the 30-second demo.
- Run `./mvnw test` one last time.

### Interview points for this checkpoint

- **"Test the behaviour that's easy to break, not the getters."** Name the three: name reuse, cascade-and-restore, and hidden-at-HTTP-level.
- **Rollback tests hide commit-time errors.** That is why one class commits for real and cleans up.
- **A guard test turns a code review rule into a failing build.** "Every native query must handle `deleted_at`" is exactly the kind of rule that is forgotten in six months.
- **What you'd do with more time:** Testcontainers for isolation, a `deleted_batch_id` instead of timestamp matching, ShedLock around the purge, and publishing a `project.deleted` event so search and caches stay in sync.