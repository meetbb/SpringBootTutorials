# Checkpoint 11: Find and fix a slow query

**One sentence:** add a rider trip-history endpoint, make it slow on purpose with 3 million trips, read the query plan, then fix it with one index and cursor pagination, and prove the fix with numbers.

> Extension after the original 9-checkpoint plan. Short format. No new dependencies.

---

## New terms (plain words)

| Term | Meaning |
|---|---|
| Query plan | The steps Postgres chooses to answer a query. `EXPLAIN` shows it, `EXPLAIN ANALYZE` runs it and shows real timings |
| Seq scan | Postgres reads every row of the table. Fine for 100 rows, terrible for 3 million |
| Index scan | Postgres jumps to matching rows through a sorted lookup structure (a B-tree) |
| Composite index | One index over several columns, sorted by the first, then the second, and so on |
| Keyset pagination | "Give me 20 rows after THIS row" instead of "skip 100000 rows" |
| Projection | Select only the columns you need, not the whole entity |

## What we'll do

1. Write the endpoint `GET /riders/{riderId}/trips` (keyset cursor, projection).
2. Seed 3 million trips with a script. Measure the slow baseline with `EXPLAIN ANALYZE`.
3. Add `V2__trip_history_index.sql`. Measure again.
4. Compare offset and keyset pagination in `psql`.
5. Add one integration test for cursor correctness.

## Design decisions

| Choice | Alternative | Why | Trade-off |
|---|---|---|---|
| Composite index `(rider_id, requested_at desc, id desc)` | Index on `rider_id` only | The index already stores rows in the order we return them, so no sort step | Bigger index, every insert and update of those columns pays to maintain it |
| Keyset pagination | `OFFSET n` | Cost stays flat on page 5000. Offset reads and throws away n rows | No "jump to page 50", only next page |
| Cursor is `(requestedAt, id)` | `requestedAt` only | Two trips can share a timestamp. The id breaks the tie so no row is skipped or repeated | Client sends two values |
| Projection record | Return `Trip` entities | Fewer columns read, no managed entities, no dirty checking | One more record to maintain |
| Seed with SQL script | Flyway migration | Flyway migrations run in every environment and test. 3M rows must not | Manual step |

## Predict first (answer before you run anything)

1. Without any new index, what will Postgres do for one rider's 20 newest trips among 3 million rows?
   - **My prediction:** Postgres reads through the entire 3 million rows to find the 20 newest trips.
   - **Correct answer:** Mostly right. It does a sequential scan (reads all 3M rows), keeps only that rider's rows, then sorts them by `requested_at` and returns the top 20. Only the primary key has an index, so Postgres has no shortcut to one rider's rows.
2. After the index, will the plan still contain a sort step? Why or why not?
   - **My prediction:** A sort step still happens, because we already keep the records in descending order (latest on top).
   - **Correct answer:** No, the sort step disappears, but not for that reason. The table itself is not kept in any order. Rows sit in the order they were inserted. The index is what is sorted: by `rider_id`, then newest `requested_at` first. Postgres jumps to the rider's section of the index, reads the first 20 entries, which are already in the right order, and stops.
3. Offset 100000 versus keyset: which gets slower as you go deeper, and why?
   - **My prediction:** Keyset gets slower the deeper we go.
   - **Correct answer:** It is the other way round. Offset gets slower. `OFFSET 100000` makes Postgres walk past 100,000 rows and throw them away before it returns your 20, so a deeper page costs more. Keyset jumps straight to the cursor (`requested_at, id` of the last row you saw) and reads only 20 rows, so page 1 and page 5000 cost about the same.

## Steps

### Tiny examples (separate from the project)

**Seq scan versus index (Swift-style thinking):** an array you search with `first(where:)` is a seq scan. A `Dictionary` lookup is an index scan. The B-tree index is a sorted dictionary on disk.

**Composite index order.** An index on `(a, b)` is sorted like a phone book: by last name, then first name. It helps `where a = ?` and `where a = ? order by b`. It does not help `where b = ?` alone.

**Keyset pagination.** Like `URLSession` calling `?after=<lastItemId>` instead of `?page=500`:

```sql
-- offset: reads 100020 rows, returns 20
select id from trip where rider_id = 'x' order by requested_at desc offset 100000 limit 20;
-- keyset: jumps straight to the cursor, reads 20 rows
select id from trip where rider_id = 'x' and (requested_at, id) < ('2026-01-01', '...') order by requested_at desc, id desc limit 20;
```

**Projection.** A constructor expression builds a small object straight from selected columns:

```java
@Query("select new com.example.UserName(u.id, u.name) from User u where u.active = true")
List<UserName> activeNames();   // record UserName(Long id, String name) {}
```

### 1. Code

`dto/TripSummary.java`
```java
public record TripSummary(UUID id, TripStatus status, Instant requestedAt) {}
```

`dto/TripPage.java`
```java
// nextBeforeAt and nextBeforeId are null on the last page
public record TripPage(List<TripSummary> trips, Instant nextBeforeAt, UUID nextBeforeId) {}
```

`repository/TripRepository.java` (add two methods; imports: `Query`, `Limit`, `List`, `Instant`, `TripSummary`)
```java
@Query("""
    select new com.sunbreathingcode.ride_hailing_service.dto.TripSummary(t.id, t.status, t.requestedAt)
    from Trip t
    where t.riderId = :riderId
    order by t.requestedAt desc, t.id desc
    """)
List<TripSummary> firstPage(String riderId, Limit limit);

// (a, b) < (x, y) is a "row comparison". Postgres can answer it with ONE index range.
@Query("""
    select new com.sunbreathingcode.ride_hailing_service.dto.TripSummary(t.id, t.status, t.requestedAt)
    from Trip t
    where t.riderId = :riderId
      and (t.requestedAt, t.id) < (:beforeAt, :beforeId)
    order by t.requestedAt desc, t.id desc
    """)
List<TripSummary> nextPage(String riderId, Instant beforeAt, UUID beforeId, Limit limit);
```

`service/RiderTripService.java`
```java
@Service
@RequiredArgsConstructor
public class RiderTripService {

    private static final int MAX_LIMIT = 100; // never let a client ask for a million rows

    private final TripRepository tripRepository;

    @Transactional(readOnly = true) // tells Hibernate and Postgres this is a read, no flush needed
    public TripPage history(String riderId, Instant beforeAt, UUID beforeId, int limit) {
        if ((beforeAt == null) != (beforeId == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "beforeAt and beforeId go together");
        }
        int size = Math.min(Math.max(limit, 1), MAX_LIMIT);
        List<TripSummary> rows = (beforeAt == null)
                ? tripRepository.firstPage(riderId, Limit.of(size))
                : tripRepository.nextPage(riderId, beforeAt, beforeId, Limit.of(size));

        // A full page means there may be more. A short page means we reached the end.
        if (rows.size() < size) {
            return new TripPage(rows, null, null);
        }
        TripSummary last = rows.get(rows.size() - 1);
        return new TripPage(rows, last.requestedAt(), last.id());
    }
}
```

`controller/RiderTripController.java`
```java
@RestController
@RequestMapping("/riders")
@RequiredArgsConstructor
public class RiderTripController {

    private final RiderTripService riderTripService;

    @GetMapping("/{riderId}/trips")
    public TripPage history(@PathVariable String riderId,
                            @RequestParam(required = false) Instant beforeAt,
                            @RequestParam(required = false) UUID beforeId,
                            @RequestParam(defaultValue = "20") int limit) {
        return riderTripService.history(riderId, beforeAt, beforeId, limit);
    }
}
```

### 2. Seed and measure the slow baseline

Start the app once so Flyway creates `trip`, then stop it. Create `scripts/seed_trips.sql`:

```sql
-- 3M trips. 10% belong to one power rider, the rest spread over 20000 riders.
insert into trip (id, rider_id, driver_id, status, pickup_lat, pickup_lng, requested_at, updated_at, version)
select gen_random_uuid(),
       case when g % 10 = 0 then 'rider-power' else 'rider-' || (g % 20000) end,
       'driver-' || (g % 5000),
       'COMPLETED',
       37.7 + random() / 10, -122.5 + random() / 10,
       now() - make_interval(secs => g * 10),
       now() - make_interval(secs => g * 10),
       0
from generate_series(1, 3000000) g;
analyze trip;  -- refresh statistics so the planner knows the table is big
```

```bash
docker exec -i ride-postgres psql -U ridehailing -d ridehailing < scripts/seed_trips.sql
docker exec -it ride-postgres psql -U ridehailing -d ridehailing
```
```sql
explain (analyze, buffers)
select id, status, requested_at from trip
where rider_id = 'rider-power' order by requested_at desc, id desc limit 20;
```
Write down: the scan type, the sort step, `Execution Time`, `Buffers: shared hit/read`.

### 3. Add the index

`src/main/resources/db/migration/V2__trip_history_index.sql`
```sql
create index trip_rider_requested_idx on trip (rider_id, requested_at desc, id desc);
```
Start the app (Flyway runs V2), then run the same `explain` again.

### 4. Try the endpoint

```bash
curl "localhost:8080/riders/rider-power/trips?limit=3"
# copy nextBeforeAt and nextBeforeId from the answer:
curl "localhost:8080/riders/rider-power/trips?limit=3&beforeAt=<value>&beforeId=<value>"
```

### 5. Test: `RiderTripHistoryTest extends AbstractIntegrationTest`

Check first that the base class is a `@SpringBootTest`, so `@Autowired` works.

```java
@Autowired RiderTripService service;
@Autowired TripRepository tripRepository;

@Test
void cursorWalksEveryTripOnceEvenWithEqualTimestamps() {
    Instant same = Instant.parse("2026-01-01T10:00:00Z");
    for (int i = 0; i < 5; i++) {
        // 3 trips share one timestamp: the id tie-break must keep them apart
        Instant at = (i < 3) ? same : same.plusSeconds(i);
        tripRepository.save(new Trip("r1", 1.0, 1.0, at));
    }
    List<UUID> seen = new ArrayList<>();
    TripPage page = service.history("r1", null, null, 2);
    while (true) {
        page.trips().forEach(t -> seen.add(t.id()));
        if (page.nextBeforeAt() == null) break;
        page = service.history("r1", page.nextBeforeAt(), page.nextBeforeId(), 2);
    }
    assertThat(seen).hasSize(5).doesNotHaveDuplicates();
}
```

## Verify and experiment

| Check | Expected |
|---|---|
| Baseline plan | `Seq Scan` (maybe parallel) plus a top-N sort, hundreds of ms or more |
| After V2 | `Index Scan using trip_rider_requested_idx`, no `Sort` node, a few ms |
| `./mvnw test -Dtest=RiderTripHistoryTest` | passes, 5 trips, no duplicates |

**Experiment (2 min):** run the query with `offset 100000 limit 20` and compare `Buffers` with the keyset form `(requested_at, id) < (...)`. Offset reads 100020 index entries, keyset reads about 20. Then try `where requested_at < now()` alone, with no `rider_id`. The index does not help, because `rider_id` is its first column.

## Interview points

- "I measure first: `EXPLAIN (ANALYZE, BUFFERS)`, and `pg_stat_statements` in production to find which queries cost the most in total."
- "The index matches the filter AND the sort order, so Postgres reads 20 entries and stops. No sort."
- "Offset pagination re-reads and discards every skipped row. Keyset cost is flat. The cost is that you lose random page jumps."
- "Indexes speed reads and slow writes. On a hot table I add the one that serves a measured query, not one per column."
- "In production I create the index with `create index concurrently` so writes are not blocked. Flyway needs that migration outside a transaction."

**Likely follow-up:** "You added the index and it is still slow. What now?"
**Answer:** read the plan again. Check that the row estimates match reality (run `analyze`), whether the query fetches wide rows (use a covering index or a projection), whether the table is bloated, and whether the connection pool or the N+1 pattern is the real cost.

## Check questions

1. Why is the `id` in the cursor and in the index? What breaks without it?
2. The index is `(rider_id, requested_at desc, id desc)`. Why will a query on `requested_at` alone not use it well?

## Do-not-forget

- Do not run `seed_trips.sql` against the test database. Testcontainers starts empty on purpose.
- The status filter and a partial index on active trips are not built here. They come back only if you want matching queries tuned.
- Remove the stray `note` table from V1 only with a new migration, never by editing V1.
- `docker compose down -v` wipes the 3M rows. Reseed after it.
