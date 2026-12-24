# IMPLEMENTATION_MAP.md

**Topic:** Design a ride-hailing backend: driver location tracking, nearest-driver matching, trip lifecycle, and live location updates to the rider.

**Stack:** Java 21, Spring Boot 3.x, Maven, PostgreSQL 16 (port 5434), Flyway, Redis 7 (GEO), Testcontainers.
**Package group:** `com.sunbreathingcode`, artifact `ride-hailing-service`.

**Rules for the whole project**
- Each checkpoint is about 60 minutes. If a checkpoint runs longer, we split it.
- Out of scope: payments, auth, maps/ETA, mobile clients, UI, Kubernetes, AWS. If interviewers might ask, I give 3 "interview points" bullets and build nothing.
- No new dependency is added without asking you first. Each checkpoint lists the dependencies it needs.

---

## Overview

| # | Checkpoint | Time | New dependency (ask first) |
|---|------------|------|----------------------------|
| 1 | Project setup | 50-60 min | web, data-jpa, flyway, postgresql driver |
| 2 | Driver location ingestion | 55-60 min | data-redis, validation, Testcontainers (Redis) |
| 3 | Nearest-driver search | 55-60 min | none |
| 4 | Trip request and matching | 60 min | Testcontainers (Postgres) |
| 5 | Trip state machine and idempotency | 60 min | none |
| 6 | Live updates with Server-Sent Events | 50-60 min | none |
| 7 | WebSocket (STOMP) and scaling | 55-60 min | spring-websocket |
| 8 | Protecting the system | 45-55 min | none |
| 9 | Integration tests | 60 min | none |

Total: about 8 to 9 hours.

---

## Checkpoint 1: Project setup
**Time:** 50-60 min

**Goal:** Docker Compose runs Postgres 16 and Redis 7, Flyway creates the `trip` table, and the app starts clean with `ddl-auto=validate`.

**Key concepts**
- Docker Compose services, ports (Postgres on 5434), and volumes
- Flyway: versioned migrations (`V1__create_trip.sql`), and why we never edit a migration that has run
- `ddl-auto=validate` vs `update`, and `open-in-view=false`
- The `Clock` bean, so we never call `Instant.now()` directly
- `Trip` entity with `@Version`, and the `TripStatus` enum (just the entity, no logic yet)

**Interview question it answers:** "How do you manage database schema changes safely in production, and why not let Hibernate generate the schema?"

**Out-of-scope interview points:** none for this checkpoint.

---

## Checkpoint 2: Driver location ingestion
**Time:** 55-60 min

**Goal:** `POST /drivers/{id}/location` validates coordinates and writes the driver's position to Redis GEO (`drivers:geo`) plus a `lastSeen` timestamp.

**Key concepts**
- Redis GEO: `GEOADD` and how it stores positions inside a sorted set (geohash score)
- Why live positions go in Redis and not Postgres (write rate, no history needed, cheap overwrite)
- `lastSeen` storage choice (a separate sorted set or hash) and why GEO has no per-member TTL
- Records as DTOs, Bean Validation (`@DecimalMin`, `@DecimalMax`), and `@RestControllerAdvice` returning 400
- Testcontainers Redis base class, with the first integration test
- iOS comparison: CoreLocation produces the stream that this endpoint receives

**Interview question it answers:** "How would you ingest and store millions of driver location updates per minute?"

**Out-of-scope interview points:** location history and replay (Kafka or a time-series DB), GPS accuracy and spoofing, batching on the client.

---

## Checkpoint 3: Nearest-driver search
**Time:** 55-60 min

**Goal:** A service method and a debug endpoint return the nearest fresh drivers within a radius, sorted by distance, with a limit. Stale drivers (not seen for 30 seconds) are excluded.

**Key concepts**
- `GEOSEARCH` (radius, `COUNT`, `ASC`) via Spring Data Redis, and why we do not use the deprecated `GEORADIUS`
- Stale filtering using the injected `Clock` and `lastSeen`
- Over-fetch then filter, and the trade-off of doing this in the app instead of Redis
- A "busy driver" set in Redis (`drivers:busy`), so busy drivers are skipped, and a first look at who sets it later
- Time-dependent tests with a fixed or mutable `Clock`

**Interview question it answers:** "How do you find the nearest available drivers quickly, and how do you handle drivers that went offline?"

**Out-of-scope interview points:** geohash vs quadtree vs S2/H3 cells, road distance vs straight-line distance (needs a maps API), sharding the geo index by city.

---

## Checkpoint 4: Trip request and matching
**Time:** 60 min

**Goal:** `POST /trips` creates a REQUESTED trip, finds the nearest available driver, and assigns them. Two requests can never get the same driver.

**Key concepts**
- JPA entity mapping and repository, using `@Transactional` with `open-in-view=false`
- Two races: one driver for two trips, and one trip assigned twice
- Optimistic locking (`@Version`, `OptimisticLockException`, 409) vs pessimistic locking vs a Redis `SET NX` claim on the driver, and why we pick one
- What happens if the DB commit and the Redis write disagree (a dual-write problem, explained, with a simple compensation)
- Testcontainers Postgres added to the test base class

**Interview question it answers:** "How do you make sure two riders are never matched to the same driver under concurrent requests?"

**Out-of-scope interview points:** dispatch optimization (batch matching vs greedy nearest), driver accept/decline and timeouts, surge pricing.

---

## Checkpoint 5: Trip state machine and idempotency
**Time:** 60 min

**Goal:** Valid transitions only (REQUESTED, MATCHED, DRIVER_ARRIVED, IN_PROGRESS, COMPLETED, CANCELLED). Invalid transitions return 409. Retrying the same request is safe.

**Key concepts**
- State machine as an enum with an allowed-transitions map, and why we do not use Spring State Machine
- A custom exception mapped to 409 in `@RestControllerAdvice`
- Idempotency: the same transition applied twice returns the same result, not an error (`Idempotency-Key` header vs natural idempotency)
- Optimistic lock failures on concurrent transitions (for example cancel vs arrive)
- Freeing the driver (clearing busy) on COMPLETED or CANCELLED

**Interview question it answers:** "How do you model a trip lifecycle so invalid or duplicate requests cannot corrupt state?"

**Out-of-scope interview points:** cancellation fees, event sourcing for trip history, saga pattern across services.

---

## Checkpoint 6: Live updates with Server-Sent Events
**Time:** 50-60 min

**Goal:** `GET /trips/{id}/stream` pushes the assigned driver's location to the rider using SSE.

**Key concepts**
- HTTP streaming and the SSE format (`text/event-stream`), versus polling
- `SseEmitter`, its timeout, cleanup on complete/error, and the thread model
- A `realtime` package: an emitter registry keyed by trip ID
- Where the push is triggered (location ingestion looks up the driver's active trip)
- Reconnect behavior and `Last-Event-ID`
- iOS comparison: `URLSession` bytes/async streams, and `AsyncStream` or Combine publishers

**Interview question it answers:** "How does the rider see the driver moving live? Why SSE and not polling?"

**Out-of-scope interview points:** mobile push notifications (APNs/FCM) when the app is backgrounded, battery impact, smoothing and interpolation on the client.

---

## Checkpoint 7: The same feature with WebSocket (STOMP)
**Time:** 55-60 min

**Goal:** Rebuild the live update over WebSocket/STOMP, compare it with SSE, and explain how it scales to many instances. The scaling part is explained, not built.

**Key concepts**
- WebSocket handshake, full-duplex vs SSE one-way
- STOMP: destinations, `SimpMessagingTemplate`, simple in-memory broker vs external broker
- SSE vs WebSocket decision table (direction, proxies, reconnect, binary, complexity)
- Multi-instance problem: the rider is connected to instance A, the driver update arrives at instance B
- Redis pub/sub backplane (explained only): publish per trip channel, each instance forwards to its local sessions, and its limits (fire-and-forget, no replay)
- iOS comparison: `URLSessionWebSocketTask`

**Interview question it answers:** "When would you choose WebSocket over SSE, and how do you scale live connections across multiple servers?"

**Out-of-scope interview points:** sticky sessions vs a shared broker, connection limits and file descriptors per node, WebSocket auth handshake.

---

## Checkpoint 8: Protecting the system
**Time:** 45-55 min

**Goal:** Rate limit driver location updates, and handle slow SSE consumers without hurting the server. UDP is explained, not built.

**Key concepts**
- A simple rate limiter (per-driver minimum interval, using Redis `SET NX PX` or an in-memory check), returning 429
- Fixed window vs sliding window vs token bucket (a short comparison)
- Slow consumers: bounded buffers, send timeouts, dropping stale updates ("latest wins"), and disconnecting dead clients
- Why only the latest position matters (back-pressure by design)
- Explain only: why a driver app might use UDP (loss is OK for position, lower latency, no head-of-line blocking) and its costs

**Interview question it answers:** "What happens when drivers send updates too fast or a rider's connection is slow? How do you protect the server?"

**Out-of-scope interview points:** API gateway rate limiting, DDoS protection, load shedding at the edge.

---

## Checkpoint 9: Integration tests
**Time:** 60 min

**Goal:** Prove the system works end to end with Testcontainers: a full trip lifecycle over HTTP, a concurrency test for double assignment, and a stale-driver test.

**Key concepts**
- `@SpringBootTest` with MockMvc and shared Testcontainers (Postgres and Redis)
- Test slicing vs full context, and test isolation (cleaning Redis and Postgres between tests)
- Concurrency test with `ExecutorService` and `CountDownLatch` (N threads request at once, exactly one wins)
- Controlling time with a mutable `Clock` to test the stale rule without `Thread.sleep`
- What integration tests catch that unit tests miss

**Interview question it answers:** "How do you test race conditions and time-based rules in a backend?"

**Out-of-scope interview points:** load testing (k6, Gatling), chaos testing, contract tests.

---

## After checkpoint 9
I write `README.md` with: the problem statement, the architecture in one diagram description, the main trade-offs, what I would change at 100x traffic, and 10 interview questions with short answers.

---

## Changes from the plan in CLAUDE.md
1. **Testcontainers is split across checkpoints.** The Redis setup comes in checkpoint 2 and the Postgres setup in checkpoint 4. Doing both in checkpoint 1 would push it past 60 minutes. Checkpoint 9 builds on that base.
2. **Checkpoint 7's scaling part is explanation only.** No Redis pub/sub code is built, which keeps it at 60 minutes and matches your scope rule.
