# Checkpoint 10: Integration tests

**One sentence:** prove the whole system works end to end against real Postgres and Redis, including the three things unit tests cannot show: a full trip life, a race for one driver, and a driver who went silent.

---

## Test map

```
AbstractIntegrationTest (base class)
 |  starts Postgres 16 + Redis 7 in Docker (Testcontainers), once per JVM
 |  empties Redis + the trip table before EVERY test
 |  gives helpers: driverAt, postLocation, requestTrip, matchedTrip, act, isBusy
 |
 +-- TripFlowIntegrationTest (+ MutableClock)   <- the 3 requested scenarios
 +-- TripControllerTest        POST /trips: nearest driver, no driver, 400
 +-- TripTransitionTest        state machine, 409, retries, driver freed
 +-- TripStreamTest            SSE: position arrives, trip-ended, 404/409
 +-- TripStreamBackpressureTest latest wins with a stuck sender
 +-- DriverRateLimitTest       429, per driver, Retry-After
 +-- Driver*ControllerTest / *ServiceTest   earlier checkpoints
```

## The three requested scenarios (`TripFlowIntegrationTest`)

| Test | What it proves | How |
|---|---|---|
| `fullTripLifecycleOverHttp` | The whole story works: visible, matched, hidden from search, arrive, start, complete, visible again; retry is safe; cancel after complete is 409 | Real HTTP calls through MockMvc, checking `/drivers/nearby` before and after |
| `driverSeen29SecondsAgoIsStillMatched` / `...30SecondsAgoIsStale...` / `staleDriverIsMatchableAgainAfterANewUpdate` | The 30 s stale rule, including the exact boundary (30 s counts as stale) and recovery | `MutableClock.advance(...)`. No `Thread.sleep` |
| `tenRidersRaceForOneDriverAndExactlyOneWins` (x5) | Exactly 1 MATCHED, 9 REQUESTED, nobody gets an error, and `drivers:busy` holds only that driver | 10 threads released together by a latch |
| `tenRidersAndThreeDriversMatchExactlyThreeWithDistinctDrivers` | 3 matches, 3 different drivers, none given twice | same technique |

## Techniques to remember

| Technique | Why |
|---|---|
| **Testcontainers** (real Postgres + Redis) | H2 or mocks behave differently (SQL rules, Redis GEO). Tests run on the same engines as production |
| **Shared containers, clean before each test** | Starting a container per test is slow. Flush Redis and delete trips instead |
| **`MutableClock` instead of `Thread.sleep`** | Time-based rules become instant and not flaky. This is why we inject `Clock` |
| **Starting gate (`CountDownLatch`)** | Threads that start one by one do not overlap. A gate makes the requests really collide |
| **`@RepeatedTest(5)`** | A race can pass by luck once. Repeating raises the chance a real bug shows up |
| **Poll, do not sleep, for async results** | `awaitContent` waits up to 3 s but returns as soon as the text arrives |
| **`ManualExecutor`** | Makes "the sender is stuck" deterministic, so the latest-wins test needs no timing |
| **Property override per test class** | Rate limit is off (0) for all tests; `DriverRateLimitTest` switches it on |

## What integration tests catch that unit tests miss
- Wiring errors: a missing bean, a wrong property, `@Version` not wired to the real table.
- Real SQL: the Flyway migration versus the entity (`ddl-auto=validate`), the status `check` constraint.
- Real Redis behaviour: GEO ordering, `SADD` atomicity, key expiry.
- Races between threads: no mock can reproduce a real collision on `SADD` and `@Version`.
- Serialization and HTTP: status codes, headers (`Retry-After`), JSON shape.

## What they do NOT prove (say this too)
- A concurrency test shows the **absence of failures in these runs**, not a proof. 5 repeats and 10 threads make a bug likely to show, not certain.
- `MockMvc` has no real network: no real socket blocking, no real Tomcat timeouts, no load balancer.
- No load or chaos testing (k6, Gatling, killing Redis). Those are separate tools.
- One test needs a real wait: the rate-limit key expires on Redis's clock, which `MutableClock` cannot move (`Thread.sleep(600)` in `DriverRateLimitTest`).

## Cleanup done in this checkpoint
- `AbstractRedisIntegrationTest` is now `AbstractIntegrationTest`, and it also starts Postgres. Tests no longer need `docker compose up`.
- Duplicate helpers and clean-up code removed from the trip tests (they were copied into three classes).
- `RideHailingServiceApplicationTests` extends the base class, so it uses the throw-away containers too.
- **Decision:** `/drivers/nearby` stays. It is a debug and support endpoint, and the tests use it. It has no authentication, so in production it would be internal only.

## Interview points
- "I test with real Postgres and Redis through Testcontainers, so the tests run on the same engines as production. The containers start once and each test begins with both stores empty."
- "For the race I release 10 threads at once from a latch against one driver and assert exactly one trip is MATCHED, nine stay REQUESTED, and `drivers:busy` holds that one driver. I repeat it 5 times, because a race can pass once by luck."
- "Time-based rules use an injected `Clock`. In tests I advance a `MutableClock` by 29 and 30 seconds, so the boundary is tested without sleeping."
- "Integration tests catch wiring, SQL, Redis semantics and races. They do not replace unit tests, and they do not prove thread safety, because a green run only shows that these runs did not fail."
- "The one real wait is the rate limit, because Redis expires keys on its own clock."

**Likely follow-up:** "How do you test race conditions and time-based rules in a backend?"
**Short answer:** Control time by injecting a clock you can move, and create real collisions by releasing many threads at the same moment with a latch, then assert the invariant (exactly one winner) rather than the order. Repeat the test, and rely on an atomic primitive in the design (`SADD`, `@Version`), because tests alone cannot prove a race-free system.

## Self-check (answer aloud)
1. Why do we use a latch to start all threads at once, and why `@RepeatedTest`?
2. Which of our tests would still pass if `tryClaim` were changed to "check `SISMEMBER`, then `SADD`" (check-then-act), and why does that make the race test valuable?

## Run
```
docker (Docker Desktop must be running)
./mvnw test
./mvnw test -Dtest=TripFlowIntegrationTest
```

## Do-not-forget (project is complete after this)
- Write `README.md`: problem statement, architecture in one diagram description, main trade-offs, what I would change at 100× traffic, 10 interview questions.
- At 100× traffic: Redis sharded by city, pub/sub backplane for several instances (Checkpoint 7 notes), per-driver rate limit in Redis costs a round trip, claim with expiry or a reconciliation job for drivers stuck busy after a crash, stale entries never cleaned from `drivers:geo`.
- Still open: your answers to the check questions of earlier checkpoints.
