## Checkpoint 7: Retention purge job

**Recap:**
- **Checkpoint 5:** deleting a project hides its tasks with the same `deleted_at`, and tasks deleted earlier keep their own.
- **Checkpoint 6:** the trash list and `restore`. Restore brings back exactly the rows that were deleted together.
- Soft-deleted rows currently stay in the database forever.

**What we'll do**
1. Add a scheduled job that **hard-deletes** rows that were soft-deleted more than N days ago.
2. Make N configurable. The default is 30 days.
3. Delete in the right order (tasks, then projects) and in small batches.
4. Test the logic directly, without waiting for a schedule.

### Design decisions

1. **Soft delete is a safety net, not a storage plan.** If we keep everything forever, tables grow, queries slow down, and privacy rules like GDPR's right to erasure can require real deletion. The purge turns "recoverable" into "recoverable for 30 days".
2. **Keep the job thin and the logic testable.** `PurgeJob` only has the schedule. `PurgeService` does the work and accepts a cutoff time. Tests call `purgeOlderThan(cutoff)` directly, so nobody waits for 3 a.m.
3. **Tasks first, then projects.** `task.project_id` is a foreign key. Deleting a project that still has tasks fails.
4. **A project is purged only if it has no remaining tasks.** This is a safety rule, not a performance one. Normally the project's tasks are already gone, because the cascade stamped them with the same or an earlier time. But if the data is ever inconsistent (for example an active task under a deleted project, which is the broken state from trap 5), the project is **skipped**, not crashed on. One bad row must not stop the whole purge.
5. **Batches.** Postgres has no `DELETE ... LIMIT`, so each batch is `DELETE ... WHERE id IN (SELECT id ... LIMIT :n)`. We repeat until a batch comes back smaller than `n`.
   Why bother: deleting a million rows in one statement holds locks for a long time and produces a huge write-ahead log. Small batches keep each transaction short.
6. **The loop itself is not `@Transactional`.** If the whole loop ran in one transaction, batching would give no benefit, because nothing commits until the end. Instead each repository method is `@Transactional` on its own, so each batch commits separately.
7. **Restore versus purge.** A restore that commits before the purge's delete sets `deleted_at` to `NULL`, and the delete's `WHERE deleted_at < cutoff` no longer matches. In Postgres, `DELETE` re-checks its condition after waiting for a row lock, so the race resolves safely. After the purge commits, the row is gone and restore gives 404.
8. **Multiple app instances.** With 3 instances, all 3 run the job. It's safe, because a delete of already-deleted rows does nothing, but wasteful. The production fix is ShedLock or a Postgres advisory lock so that only one instance runs it. Mention it, don't build it.
9. **Log counts only.** Purge is irreversible. Log how many rows were removed, never names or content.

### Step 1: Configuration

In `application.properties`:

```properties
softdelete.retention-days=30
softdelete.purge.cron=0 0 3 * * *
softdelete.purge.batch-size=1000
```

The cron expression has six fields (second, minute, hour, day, month, weekday), so `0 0 3 * * *` is "03:00:00 every day".

### Step 2: Turn on scheduling

Create `config/SchedulingConfig.java`:

```java
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
```

Without `@EnableScheduling`, `@Scheduled` methods are silently ignored.

### Step 3: Two batch-delete methods

In `TaskRepository`:

```java
@Transactional
@Modifying
@Query(value = "DELETE FROM task WHERE id IN (" +
        "  SELECT id FROM task " +
        "  WHERE deleted_at IS NOT NULL AND deleted_at < :cutoff " +
        "  LIMIT :batchSize)",
        nativeQuery = true)
int purgeBatch(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);
```

In `ProjectRepository`:

```java
@Transactional
@Modifying
@Query(value = "DELETE FROM project WHERE id IN (" +
        "  SELECT p.id FROM project p " +
        "  WHERE p.deleted_at IS NOT NULL AND p.deleted_at < :cutoff " +
        "    AND NOT EXISTS (SELECT 1 FROM task t WHERE t.project_id = p.id) " +
        "  LIMIT :batchSize)",
        nativeQuery = true)
int purgeBatch(@Param("cutoff") Instant cutoff, @Param("batchSize") int batchSize);
```

- Both are native and intentionally ignore `@SQLRestriction`, since they must see deleted rows. They state the condition themselves, as in earlier checkpoints.
- `deleted_at IS NOT NULL` is the line that protects **active** rows. Without it, a `NULL` timestamp would never be `< :cutoff` anyway, but the explicit check makes the intent obvious and safe against edits.
- The `NOT EXISTS` is **inside** the subquery, so `LIMIT` applies after the skipped projects are filtered out. Otherwise skipped projects could fill every batch and the loop would stop too early.
- `@Transactional` here is `org.springframework.transaction.annotation.Transactional`.

### Step 4: The service

Create `service/PurgeResult.java`:

```java
public record PurgeResult(int tasks, int projects) {}
```

Create `service/PurgeService.java`. I'm writing the constructor by hand, because Lombok's generated constructor can't take `@Value` parameters cleanly:

```java
@Service
public class PurgeService {

    private static final Logger log = LoggerFactory.getLogger(PurgeService.class);

    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final Clock clock;
    private final int retentionDays;
    private final int batchSize;

    public PurgeService(TaskRepository taskRepository,
                        ProjectRepository projectRepository,
                        Clock clock,
                        @Value("${softdelete.retention-days}") int retentionDays,
                        @Value("${softdelete.purge.batch-size}") int batchSize) {
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.clock = clock;
        this.retentionDays = retentionDays;
        this.batchSize = batchSize;
    }

    public PurgeResult purgeExpired() {
        return purgeOlderThan(clock.instant().minus(Duration.ofDays(retentionDays)));
    }

    public PurgeResult purgeOlderThan(Instant cutoff) {
        int tasks = inBatches(() -> taskRepository.purgeBatch(cutoff, batchSize));        // children first
        int projects = inBatches(() -> projectRepository.purgeBatch(cutoff, batchSize));  // then parents
        log.info("Purge finished: {} tasks, {} projects removed (cutoff {})", tasks, projects, cutoff);
        return new PurgeResult(tasks, projects);
    }

    private int inBatches(IntSupplier batch) {
        int total = 0;
        int removed;
        do {
            removed = batch.getAsInt();
            total += removed;
        } while (removed >= batchSize);
        return total;
    }
}
```

Note that `purgeOlderThan` has **no** `@Transactional`, on purpose (decision 6).

### Step 5: The job

Create `job/PurgeJob.java`:

```java
@Component
public class PurgeJob {

    private static final Logger log = LoggerFactory.getLogger(PurgeJob.class);

    private final PurgeService purgeService;

    public PurgeJob(PurgeService purgeService) {
        this.purgeService = purgeService;
    }

    @Scheduled(cron = "${softdelete.purge.cron}")
    public void run() {
        try {
            purgeService.purgeExpired();
        } catch (RuntimeException e) {
            log.error("Purge failed; will retry on the next run", e);
        }
    }
}
```

### Step 6: Tests

Create `SoftDeletePurgeTest` (`@SpringBootTest` and `@Transactional`, with `PurgeService`, `ProjectService`, `TaskService`, `ProjectRepository`, `EntityManager` and `Clock` autowired).

**Do not remove `@Transactional` from this class.** A purge test with a future cutoff would otherwise hard-delete **every** soft-deleted row in your dev database, including your manual Postman data. With `@Transactional` everything rolls back, so the purge happens only inside the test.

For counting, add a small helper to the test class:

```java
private long count(String table, UUID id, String column) {
    projectRepository.flush();
    return ((Number) em.createNativeQuery("SELECT count(*) FROM " + table + " WHERE " + column + " = :id")
            .setParameter("id", id).getSingleResult()).longValue();
}
```

The tests (the cutoff `clock.instant().plusSeconds(60)` means "anything deleted so far counts as expired"):

1. **Expired project and its tasks are removed.** Create a project with 2 tasks, delete the project, `purgeService.purgeOlderThan(future)`. Then `count("project", projectId, "id")` is 0 and `count("task", projectId, "project_id")` is 0.
2. **Recently deleted rows are kept.** Same setup, but use the cutoff `clock.instant().minus(Duration.ofDays(30))`. Both counts stay at 1 and 2.
3. **Active rows are never touched.** Create a project and a task and don't delete them. Purge with the future cutoff. The counts stay at 1 and 1.
4. **An inconsistent project is skipped, not crashed on.** Create a project and a task. Soft-delete **only the project**, with native SQL (`UPDATE project SET deleted_at = now() WHERE id = :id`), the same trick as the trap 5 test. Purge with the future cutoff. It must not throw, and `count("project", projectId, "id")` stays 1.

Tests 1 and 4 are the important ones. Run `./mvnw test`.

### Step 7: Watch it run for real (3 minutes)

1. Temporarily set:
   ```properties
   softdelete.retention-days=0
   softdelete.purge.cron=*/30 * * * * *
   ```
   This runs the purge every 30 seconds, and anything already deleted is "expired".
2. Start the app and create a project with tasks in Postman. Delete the project.
3. Within 30 seconds the console should show `Purge finished: 2 tasks, 1 projects removed ...` (your numbers).
4. In psql, `SELECT count(*) FROM project WHERE deleted_at IS NOT NULL;` should be 0. The trash list is empty, and restoring the old id gives 404.
5. **Put the properties back to 30 days and `0 0 3 * * *`.** Leaving retention at 0 would purge everything every 30 seconds, and the trash would be useless.

### Interview points

- **"Soft delete isn't a retention policy."** Keeping everything forever costs storage, slows queries, and can break privacy rules. The purge makes the recovery window a real, limited promise.
- **Why batches?** Short transactions, small locks, and a bounded write-ahead log.
- **Why children before parents?** The foreign key. And why we skip, not crash, on an inconsistent parent.
- **GDPR honesty:** deleting from the database doesn't remove data from backups, search indexes or caches. A real answer includes those, which is the "stretch goal" of publishing a `project.deleted` event.
- **Multiple instances:** ShedLock or an advisory lock, because every instance runs the schedule.