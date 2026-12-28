# DB Concepts: Composite Index, Keyset Pagination, Projection Record

These three ideas appear together in Checkpoint 11 (`GET /riders/{riderId}/trips`). Each one fixes a different part of the same slow query:

| Concept | Problem it fixes | Where it lives |
|---|---|---|
| Composite index | Finding one rider's trips among millions, already sorted | Postgres (`V2__trip_history_index.sql`) |
| Keyset pagination | Page 5000 being slower than page 1 | The SQL / HQL `where` clause |
| Projection record | Loading 9 columns and tracking entities when you need 3 | Java (`TripSummary` record) |

Diagrams are in `docs/diagrams/` and embedded below.

---

# Part 1: Composite index

## 1.1 What it is, in plain words

An **index** is a second, sorted copy of some columns of a table, with a pointer from every entry back to the full row. A **composite index** (also called a multi-column index) sorts by several columns at once: first by column A, then by column B inside each A, then by column C inside each B.

Think of a phone book. It is sorted by last name, then by first name, then by phone number. "Find every Patel" is instant. "Find every person called Meet" is not, because Meets are spread across the whole book.

## 1.2 Why it exists

Without an index, the only way Postgres can answer `where rider_id = 'rider-power'` is a **sequential scan**: read every row, keep the matching ones. With 3 million rows that is millions of reads for 20 results. And if the query also says `order by requested_at desc`, Postgres must then **sort** all the matching rows before it can give you the top 20.

A composite index on `(rider_id, requested_at desc, id desc)` solves both at once: it finds the rider's section directly, and the entries inside that section are already in the order you want.

## 1.3 How it works, step by step

![Composite index structure](diagrams/composite-index-structure.svg)

Postgres stores a standard index as a **B-tree**: a tree of sorted pages (8 KB blocks).

1. **Root page** says "riders a to m are in this child page, n to z in that one".
2. Postgres **walks down** the tree comparing the search key (`rider-power`) against each page. About 3 to 4 page reads for millions of entries.
3. It lands on a **leaf page**, the bottom level. Leaf entries hold `(rider_id, requested_at, id)` plus a **TID** (a pointer: which table page, which row slot).
4. Leaf pages are **linked sideways** in sorted order. Postgres reads entries left to right. For our query they are already newest-first, so there is no Sort step.
5. After 20 entries, `LIMIT 20` stops the scan.
6. For each entry, Postgres follows the TID to the table row to fetch the columns the query selects (the dashed arrows in the diagram).

You can see the result with:

```sql
explain (analyze, buffers)
select id, status, requested_at from trip
where rider_id = 'rider-power'
order by requested_at desc, id desc
limit 20;
```
Before the index you see `Seq Scan` and a `Sort`. After it you see `Index Scan using trip_rider_requested_idx` and no `Sort`.

## 1.4 Column order is everything

![Which queries can use the index](diagrams/composite-index-leftmost.svg)

The index is only sorted usefully from the **left**. This is called the **leftmost-prefix rule**: the index helps queries that use `rider_id`, or `rider_id` and `requested_at`, or all three, in that order. It does not help a query that skips the first column.

How to choose the order:

1. **Equality columns first** (`rider_id = ?`).
2. **Then the column you sort or range-filter on** (`requested_at`).
3. **Then tie-breakers** (`id`).

Putting `requested_at` first would be wrong here: entries for one rider would be scattered through the whole index.

## 1.5 Real-world examples

| App | Query | Composite index |
|---|---|---|
| Uber / ride hailing | A rider's trip history, newest first | `(rider_id, requested_at desc, id desc)` |
| Banking | An account's statement for March | `(account_id, posted_at)` |
| E-commerce | A customer's orders, newest first | `(customer_id, created_at desc)` |
| E-commerce | Products in a category, cheapest first | `(category_id, price)` |
| Social media | One user's posts for their profile page | `(author_id, created_at desc)` |
| Chat app | Messages in one conversation | `(conversation_id, sent_at)` |

The pattern is always: "everything belonging to ONE owner, in time order".

## 1.6 SQL examples

```sql
-- create it (Flyway migration in this project)
create index trip_rider_requested_idx on trip (rider_id, requested_at desc, id desc);

-- uses it fully: jump + already sorted
select * from trip where rider_id = 'r1' order by requested_at desc, id desc limit 20;

-- uses it: jump, then a range inside the rider
select * from trip where rider_id = 'r1' and requested_at >= now() - interval '30 days';

-- does NOT use it well: first column missing
select * from trip where requested_at < now() - interval '1 day';

-- covering index: store extra columns so Postgres may skip the table entirely
create index trip_rider_cover_idx on trip (rider_id, requested_at desc, id desc) include (status);
-- (an "index-only scan"; also needs the table's visibility map to be up to date, run VACUUM)

-- see all indexes and their size
select indexname, pg_size_pretty(pg_relation_size(indexname::regclass)) from pg_indexes where tablename = 'trip';
```

## 1.7 Advantages, disadvantages, pitfalls

| Advantages | Disadvantages |
|---|---|
| Turns millions of reads into dozens | Every INSERT, UPDATE of an indexed column and DELETE must also update the index, so writes get slower |
| Gives sorted output for free (no Sort step) | Uses disk space and memory, often a large fraction of the table size |
| One index serves several query shapes (the leftmost prefixes) | Too many indexes slow writes and confuse the planner |

Pitfalls:
- **Wrong column order.** The index exists but the query cannot use it.
- **Redundant indexes.** `(rider_id, requested_at)` already serves `where rider_id = ?`, so a separate index on `rider_id` alone is mostly wasted.
- **Functions on the column.** `where lower(rider_id) = ?` cannot use an index on `rider_id`. You would need an expression index.
- **Stale statistics.** After a bulk load, run `analyze trip;` or the planner may still pick a seq scan.
- **Small tables.** For 100 rows, a seq scan is faster. The planner is right to ignore the index.
- **The `desc` in our index is for readability here.** Postgres can scan an ascending index backwards, so with both columns descending it is not strictly required. It matters when directions are mixed (`a asc, b desc`).
- **Production creation.** Use `create index concurrently` so writes are not blocked. It cannot run inside a transaction, so Flyway needs special handling for that.

## 1.8 Compared with related ideas

| Concept | Difference |
|---|---|
| Single-column index | Sorts by one column only. Cannot give "this rider's trips in time order" without a sort |
| Two separate indexes (`rider_id`) and (`requested_at`) | Postgres can combine them (bitmap AND) but cannot give sorted output, and it is slower than one composite index |
| Covering index (`INCLUDE`) | A composite index plus extra stored columns so the table is not touched |
| Partial index (`where status = 'IN_PROGRESS'`) | Indexes only some rows. Small and fast for "active trips" |
| Primary key | A unique index Postgres creates automatically |

---

# Part 2: Keyset pagination

## 2.1 What it is, in plain words

**Pagination** means returning a long list in small pages. There are two ways to say where the next page starts:

- **Offset:** "skip the first 100000 rows, give me 20". (Position-based.)
- **Keyset** (also called cursor or seek pagination): "give me 20 rows that come after THIS row". (Row-based.)

It is like a bookmark versus counting pages from the front of a 5000-page book every time. If you know iOS: it is `?after=<lastItemId>` in your URLSession call, instead of `?page=500`.

## 2.2 Why it exists

`OFFSET 100000` forces Postgres to find 100,000 rows, count them, and **throw them away** before returning your 20. The deeper the page, the more work. The same endpoint is fast on page 1 and slow on page 5000.

Offset also gives wrong results when data changes between requests. If a new trip arrives while the user scrolls, every row shifts by one and page 2 repeats the last row of page 1.

## 2.3 How it works, step by step

![Offset versus keyset](diagrams/keyset-vs-offset.svg)

1. **First page:** no cursor. Run the query with `order by requested_at desc, id desc limit 20`.
2. The server looks at the **last row** returned and puts its `(requested_at, id)` into the response as `nextBeforeAt` and `nextBeforeId`. This is the **cursor**.
3. The client sends the cursor back with the next request.
4. The server adds one condition: `(requested_at, id) < (:beforeAt, :beforeId)`. This is a **row comparison**: it means "strictly after this row in sort order".
5. Postgres uses the composite index to **jump straight to the cursor position** and reads the next 20 entries.
6. If fewer than 20 rows come back, there is no next page, and the cursor is `null`.

Why `id` is part of the cursor: two trips can have the same `requested_at`. Without a tie-breaker, `requested_at < :cursor` would skip the trips that share the cursor's timestamp. Adding the unique `id` makes the sort order unique, so every row has exactly one position.

## 2.4 SQL examples

```sql
-- Offset: cost grows with the number skipped
select id, status, requested_at from trip
where rider_id = 'rider-power'
order by requested_at desc, id desc
offset 100000 limit 20;

-- Keyset page 1
select id, status, requested_at from trip
where rider_id = 'rider-power'
order by requested_at desc, id desc
limit 20;

-- Keyset next page: cursor from the last row of the previous page
select id, status, requested_at from trip
where rider_id = 'rider-power'
  and (requested_at, id) < ('2026-12-01 10:15:00+00', 'b7f1c2de-0000-0000-0000-000000000000')
order by requested_at desc, id desc
limit 20;
```
Compare the `Buffers` line in `explain (analyze, buffers)` for the first and third query.

## 2.5 Real-world examples

- **Social media:** infinite-scroll feeds. Instagram-style "load more" sends a cursor, not a page number, because new posts keep arriving at the top.
- **Banking:** a transaction list that must not repeat or skip a payment while new ones post.
- **E-commerce:** an order-history screen, and admin export jobs that walk millions of orders in batches (`where id > :lastId order by id limit 1000`).
- **Ride hailing:** trip history, and background jobs that scan all trips in batches.
- Many public APIs (Stripe, Slack, GitHub GraphQL) use cursors for the same reasons.

## 2.6 Advantages, disadvantages, pitfalls

| Advantages | Disadvantages |
|---|---|
| Cost does not grow with depth | No "jump to page 50", only next (and previous with extra work) |
| Stable under inserts and deletes: no repeats, no gaps | Needs a unique, stable sort order |
| Works well with a matching composite index | The cursor must be built and returned by the server |
| Simple SQL | Total count and "page 3 of 80" are not free |

Pitfalls:
- **Non-unique sort** (no tie-breaker) silently skips or repeats rows.
- **Sort and index mismatch.** The `order by` must match the index order, otherwise the speed benefit disappears.
- **Lossy cursors.** If you round `requested_at` to milliseconds in JSON but the database stores microseconds, the comparison can miss rows. Return the exact value.
- **Mutable sort columns.** If you sort by `updated_at` and rows change while the user scrolls, they can jump positions. Prefer a column that never changes, such as `requested_at`.
- **Trusting the client.** Treat the cursor as untrusted input (validate types). In public APIs it is often encoded (base64) so clients do not depend on its shape.
- **Page size.** Always cap `limit` on the server (`MAX_LIMIT = 100`).

## 2.7 Compared with related ideas

| | Offset | Keyset |
|---|---|---|
| Cost at depth | Grows | Flat |
| Stable when data changes | No | Yes |
| Jump to page N | Yes | No |
| Needs unique sort | No | Yes |
| Good for | Small data, admin tables | Feeds, histories, big tables, batch jobs |

---

# Part 3: Projection record

## 3.1 What it is, in plain words

A **projection** means selecting only some columns. A **projection record** is a small Java `record` that holds just those columns. In SQL terms it is `select id, status, requested_at` instead of `select *`, and in Java terms it is a `TripSummary` instead of a `Trip`.

## 3.2 Why it exists

Loading a JPA entity does more than read columns:

- It reads **every** column (9 for `Trip`), even if the screen shows 3.
- Hibernate puts the entity in the **persistence context**, a per-transaction in-memory map of "managed" objects. It keeps a snapshot of each one.
- At commit, Hibernate does **dirty checking**: it compares each managed entity with its snapshot to decide which `UPDATE` statements to send.

That machinery is valuable when you change data and wasteful when you only display it. A projection skips all of it.

## 3.3 How it works, step by step

![Entity versus projection](diagrams/projection-record.svg)

```java
// the record: plain, immutable, 3 fields
public record TripSummary(UUID id, TripStatus status, Instant requestedAt) {}

// the query: a "constructor expression"
@Query("""
    select new com.sunbreathingcode.ride_hailing_service.dto.TripSummary(t.id, t.status, t.requestedAt)
    from Trip t
    where t.riderId = :riderId
    order by t.requestedAt desc, t.id desc
    """)
List<TripSummary> firstPage(String riderId, Limit limit);
```

1. Hibernate turns the HQL into `select t.id, t.status, t.requested_at from trip t where ...`. Only 3 columns cross the network.
2. For each result row it calls `new TripSummary(id, status, requestedAt)`.
3. The records are plain objects. They are not managed, so there is no snapshot and no dirty checking.
4. The service returns them inside `TripPage`, and Jackson writes them as JSON.

The `select new` arguments must match the record's constructor in **order and type**, and the class name must be fully qualified.

## 3.4 Real-world examples

- **Order list:** show `id, status, total, createdAt`, not the whole order with 30 columns and line items.
- **Social profile page:** list of posts with `id, title, createdAt`. The post body is loaded only when opened.
- **Bank statement row:** `date, description, amount`.
- **Uber trip history:** `id, status, requestedAt` for the list. A separate call loads one trip's full details.

## 3.5 Advantages, disadvantages, pitfalls

| Advantages | Disadvantages |
|---|---|
| Fewer columns read and sent | Another type to write and keep in sync |
| No persistence-context memory or dirty checking | Cannot be modified and saved back |
| Immutable and a natural API shape | Must be rebuilt if the query changes |
| Combines with a covering index for index-only scans | |

Pitfalls:
- **Mixing up use cases.** If you load a `TripSummary` and then want to update the trip, you must load the `Trip` entity.
- **Constructor mismatch** shows up as a startup or runtime error, not at compile time.
- **Leaking entities.** Returning `Trip` straight from a controller exposes every column (and the `version` field) to clients.
- **Over-engineering.** For a single-row lookup that you will modify, the entity is the right choice.

## 3.6 Compared with related ideas

| Option | Example | Use when |
|---|---|---|
| Entity | `Trip` | You will modify and save it |
| Class or record projection (constructor expression) | `select new ...TripSummary(...)` | Read-only, explicit and type-safe. Used in this project |
| Interface projection | `interface TripSummary { UUID getId(); }` | Quick read-only views. Spring creates a proxy |
| `Tuple` or `Object[]` | `select t.id, t.status` | Ad-hoc results, no type safety |
| JSON column or `JdbcTemplate` mapping | | Very hot paths where JPA overhead matters |

---

# How the three work together

```
GET /riders/rider-power/trips?limit=20&beforeAt=...&beforeId=...
      |
      v
 Projection record  ->  select only id, status, requested_at
 Keyset pagination  ->  where (requested_at, id) < cursor
 Composite index    ->  (rider_id, requested_at desc, id desc) serves both the filter and the order
```

Remove any one and the endpoint gets worse: without the index it scans 3M rows, without keyset deep pages crawl, and without the projection every row costs more memory and bandwidth.

# Summary

- A **composite index** is a sorted structure over several columns. Put equality columns first, then the sort column, then a tie-breaker. It makes reads fast and writes a little slower.
- **Keyset pagination** says "after this row" instead of "skip N rows". Its cost stays flat and its results stay stable, at the price of no random page jumps.
- A **projection record** reads only the columns you need into a plain object, skipping entity tracking. Use it for read-only lists, and use entities when you will change the data.

# 5 interview questions

**1. Why does column order matter in a composite index?**
The index is sorted by the first column, then the second inside each first value, and so on. Postgres can only jump to a position using a leftmost prefix of the columns. An index on `(rider_id, requested_at)` serves `where rider_id = ?` but not `where requested_at < ?`. Put equality columns first, then the sort or range column.

**2. Why is offset pagination slow on deep pages, and what is the alternative?**
`OFFSET n` makes the database read and discard n rows before returning the page, so the cost grows with n. The alternative is keyset pagination: filter with `where (sort_cols) < (last row's values)` so the index jumps straight to the position and reads only one page. The trade-off is no random page access.

**3. Why include `id` in the cursor?**
Sort columns like `requested_at` are not unique. If two rows share the cursor's timestamp, `requested_at < :cursor` skips the ones that were not yet returned. Adding the unique `id` gives every row a distinct position in the order, so no row is skipped or repeated. The index needs `id` too, so it can serve the row comparison.

**4. What is the cost of adding an index?**
Every insert, delete and update of an indexed column also updates the index, so writes slow down, and the index uses disk and memory. Add indexes for measured, frequent queries (check `EXPLAIN` and `pg_stat_statements`), drop redundant ones, and on busy tables create them with `create index concurrently`.

**5. When would you use a projection instead of an entity in Spring Data JPA?**
For read-only queries that need a few columns, such as list and history endpoints. A projection reads fewer columns and avoids the persistence context and dirty checking. Use the entity when you will modify and save the row, because only managed entities get change tracking and optimistic locking (`@Version`).

**Likely follow-up:** "The index exists but Postgres still does a seq scan. Why?"
Check: the query does not match the leftmost columns, a function is wrapped around the column, the statistics are stale (`analyze`), the table is small, or the filter matches most of the table so a scan really is cheaper. `EXPLAIN (ANALYZE)` shows what the planner chose and how far its row estimates were from reality.
