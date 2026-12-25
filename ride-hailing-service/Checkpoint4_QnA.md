# Checkpoint 4: Questions and Answers

## Part 1: Concept questions

### 1. When is Option A (`@Version`, optimistic locking) best?

Optimistic locking means: "Don't lock anything. When saving, check that nobody changed the row since I read it. If somebody did, fail and retry."

Use it when:
- **Conflicts are rare.** Two people editing the same row at the same moment is unusual (a user profile, a trip, a settings page).
- **The update is read, change, save on one row.** `@Version` protects exactly one row.
- **Time passes between read and write.** For example a user opens an edit form, thinks for 2 minutes, then saves. You can't hold a lock for 2 minutes.
- **A retry or a "please reload" message is cheap.**

Why it's good: no locks, no waiting, no deadlocks, and it scales well.
Its cost: when conflicts are common, many requests fail and retry, which wastes work.

In our project: two requests changing the **same trip** (cancel vs arrive). That's checkpoint 5.

### 2. When is Option B (pessimistic lock, `SELECT ... FOR UPDATE`) best?

Pessimistic locking means: "Lock the row first. Everyone else waits until I'm done."

Use it when:
- **Conflicts are common** on the same row (a hot row such as the last ticket, a shared counter, a wallet balance).
- **The work is expensive or can't be repeated safely**, so you'd rather make others wait than redo or undo it.
- **The transaction is short**, because locks hold a DB connection while they wait.

Its costs: waiting requests pile up, you can get **deadlocks** (A waits for B and B waits for A), and a held lock keeps a connection busy.

Why not here: the driver is not a row in Postgres. It lives in Redis, so there is nothing to `SELECT ... FOR UPDATE`.

Quick comparison:

| | Optimistic (`@Version`) | Pessimistic (`FOR UPDATE`) |
|---|---|---|
| Idea | Detect conflict at save time | Prevent conflict by locking first |
| Waiting | None | Others wait |
| On conflict | Fail, then retry or return 409 | Never fails, but is slower |
| Best for | Rare conflicts | Frequent conflicts on one hot row |

### 3. What is `SADD`?

`SADD` is the Redis command **S**et **ADD**. A Redis *set* is a bag of unique values (no duplicates, no order).

```
SADD drivers:busy driver-1   -> 1   (added: it was not there before)
SADD drivers:busy driver-1   -> 0   (not added: it was already there)
```

The return value is the important part. **1 means "I put it in", and 0 means "someone else already did."**
Redis runs one command at a time, so if two requests send `SADD drivers:busy driver-1` together, one gets 1 and the other gets 0. Never both 1. That makes it a safe "claim".

In code: `redis.opsForSet().add(BUSY_KEY, driverId)` returns `Long` (1 or 0).

### 4. What is `SISMEMBER`?

`SISMEMBER` means "**is** this value a **member** of the set?" It only asks and never changes anything.

```
SISMEMBER drivers:busy driver-1   -> 1  (yes, it is in the set)
SISMEMBER drivers:busy driver-9   -> 0  (no)
```

Your `DriverSearchService` uses the multi-value version, `SMISMEMBER`, to ask about many drivers in one round trip.

The trap is using `SISMEMBER` followed by `SADD` (check-then-act):

```
Request A: SISMEMBER d1 -> 0 (free)
Request B: SISMEMBER d1 -> 0 (free)    <- B asks before A has written
Request A: SADD d1      -> 1
Request B: SADD d1      -> 0 (but if B ignored this result, both would "win")
```

The gap between the check and the write is where the race lives. `SADD` alone has no gap, because the check and the write are one command.

### 5. Race 2 with a diagram: one trip assigned twice

Setup: trip `T1` is in the database at `version = 0`, status `REQUESTED`. Two requests both try to match it at the same moment.

```
 Request A                    Postgres (trip T1, version = 0)                 Request B
    |                                      |                                      |
    |-- load T1 ------------------------->|                                      |
    |<-- T1 (version 0) ------------------|                                      |
    |                                      |<------------------ load T1 ---------|
    |                                      |------ T1 (version 0) -------------->|
    |                                      |                                      |
    | (A sets driver = d1, MATCHED)        |       (B sets driver = d2, MATCHED)  |
    |                                      |                                      |
    |-- UPDATE trip                        |                                      |
    |   SET driver=d1, version=1           |                                      |
    |   WHERE id=T1 AND version=0 ------->|                                      |
    |<-- 1 row updated. SUCCESS ----------|    (row is now version 1)            |
    |                                      |                                      |
    |                                      |<-- UPDATE trip                       |
    |                                      |    SET driver=d2, version=1          |
    |                                      |    WHERE id=T1 AND version=0 -------|
    |                                      |--- 0 rows updated (version is 1) --->|
    |                                      |                                      |
    |                                      |   Hibernate sees 0 rows and throws   |
    |                                      |   OptimisticLockException.           |
    |                                      |   Spring wraps it as                 |
    |                                      |   ObjectOptimisticLockingFailure-    |
    |                                      |   Exception, and we return 409.      |
```

Key points:
- The `WHERE ... AND version = 0` part is the whole trick. The database itself refuses the second update.
- A wins and B gets 409. Without `@Version`, B's update would silently overwrite A's (a "lost update"), and the trip would end up with driver `d2`.
- B's rider gets a 409 and can reload to see the real state. Nothing was corrupted.
- This is the same idea as HTTP `ETag` with `If-Match`: "update only if it is still the version I saw".

Why we can't trigger this in checkpoint 4: one request creates and matches the trip in the same call, so no second request knows the trip exists yet. It becomes real in checkpoint 5 (cancel vs arrive).

### 8. What is Testcontainers?

Testcontainers is a Java library that **starts real Docker containers from inside your tests**, and removes them when the tests finish.

Why use it:
- The test talks to a **real Postgres and a real Redis**, the same ones we use in production. Fake or in-memory databases (like H2) behave differently. For example, they don't enforce the same SQL rules, and they have nothing like Redis `GEOSEARCH`.
- Every run starts from a **clean, empty** database. No leftover data from your last run.
- Nobody has to start `docker compose` before running `./mvnw test`. Docker Desktop just needs to be running.

Simpler alternative: run the tests against the compose database. We stopped doing that because tests would pollute your dev data and fail on a machine without compose running.

iOS comparison: like launching a fresh simulator with a clean app install for every test run.

### 9. What is the purpose of `PostgreSQLContainer`?

`PostgreSQLContainer` is the Testcontainers class that represents "a Postgres database running in Docker".

```java
@Container
@ServiceConnection
static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16");
```

Line by line:
- `new PostgreSQLContainer("postgres:16")` says to start the Postgres 16 image, the same major version as production.
- It picks a **random free port** and generates a username and password, so it never clashes with your compose Postgres on 5434.
- `@Container` tells JUnit to start it before the tests and stop it afterwards.
- `@ServiceConnection` tells Spring Boot to read the container's URL, user and password and use them for the datasource. It also overrides `application.properties`. Flyway then runs `V1` on the empty container.

Without `@ServiceConnection`, you would have to copy the random port and credentials into Spring properties by hand.

---

## Part 2: Feedback on my predictions

### Prediction 1 (question 6): Correct

> "Redis decides who gets the driver. `@Version` only decides whether the row can be updated or not."

Redis decides who gets the driver. `@Version` guards a **single row**. Two riders create two **different** trip rows, and each row has its own version, so Postgres never sees a conflict between them.

### Prediction 2 (question 7): Partly wrong. Three corrections

My answer said the trip shows "pending" until a driver is allocated, that `drivers:busy` having value 0 means a driver is free, and that the response is notified later.

1. **Status is not "pending", and it doesn't wait.** The whole flow happens inside one request.
   - Driver found: the trip is saved as `REQUESTED`, then the driver is claimed, then the trip is updated to `MATCHED`. The response says `MATCHED`.
   - No driver found: the trip stays `REQUESTED`. We don't wait for one.
   - The status name is `REQUESTED`, not "pending".
2. **`drivers:busy` is a set of driver IDs, not a counter with 0 or 1.** The 0 or 1 is what `SADD` **returns** (1 = I claimed it, 0 = someone else had it). A driver ID **in** the set means the driver is **taken**. A **free** driver is simply **not in** the set.
3. **There is no later notification.** The rider gets the answer in the same HTTP response. Live updates come later, in checkpoint 6.

Correct version: after the first `POST /trips` with one driver nearby, `trip` has one row with `status = MATCHED`, `driver_id = d1`, `version = 1`. `drivers:busy` contains `d1`.

---

## Part 3: Feedback on my check-question answers

### Check question 1: Correct, with one wording fix

> "`@Version` does not stop it because it only tracks which version a row was updated. `SADD` stops it because it is atomic, so only one rider can access it at a time."

The idea is right. The fix is in the last part. It's not that only one rider can access it at a time. Both riders **do** send `SADD`. Redis runs the commands one after another, and the first gets `1` while the second gets `0`. So say: **"Atomic means the check and the write are one indivisible step, so exactly one caller gets 1 back."**

Interview-ready answer: "`@Version` protects one row from lost updates. Two riders are two different rows, so it can't see the conflict. I claim the driver with `SADD`, which is atomic, so exactly one request gets 1."

### Check question 2: Partly right, and the main reason is missing

> "It will increase latency and make it harder to trace where the request failed."

Both points are real but minor. The two real problems are:

1. **A DB connection is held during Redis network calls.** One `@Transactional` keeps a connection from the pool checked out for the whole method, including the search and claim in Redis. Under load the pool runs out and requests queue up, even though the database is doing nothing.
2. **The rollback can't undo Redis, so "all or nothing" is false.** If the transaction rolls back after `SADD` succeeded, the driver stays in `drivers:busy` while the trip row vanished. A driver is stuck busy with no trip. This is the more important reason.

Interview-ready answer: "A transaction only covers Postgres. Wrapping a Redis call in it holds a connection during network I/O and gives a false promise of rollback, because Redis keeps the claim. So I make small separate saves and compensate by hand (`release`) if the second one fails."

---

## Part 4: One-line summary to remember

> Two riders, one driver = a race between two different rows, so `@Version` can't help. `SADD` is the atomic claim in Redis. The one trip changed twice race is what `@Version` is for. Postgres and Redis can't share a transaction, so we order the steps and compensate.
