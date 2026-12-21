# What we're building

**Interview question:** "How would you implement caching for frequently accessed data?"

A small Spring Boot service that answers this the way a production system would, not just "put `@Cacheable` on a method". The domain is deliberately tiny: a read-heavy product catalog (`Product`). One table is enough to show every caching problem that matters.

The service will have:
- A slow baseline read (database plus a simulated slow query), so we can **measure** the cache instead of claiming it helps.
- **Cache-aside** with Redis through Spring's cache abstraction: read the cache first, fall back to the database, store the result.
- A TTL (time to live) on every entry, so stale data fixes itself even if an eviction is missed.
- Invalidation on update and delete, so users don't see old prices.
- Protection against the three classic failures: **stampede** (many requests rebuild the same entry), **penetration** (requests for ids that don't exist always hit the DB) and **stale reads**.
- Hit and miss metrics, so you can say "the hit ratio is 95%" in the interview.
- A few integration tests that prove the cache is actually used and actually invalidated.

Out of scope on purpose: UI, authentication, a multi-node Redis cluster, a local in-process (L1) cache on top of Redis. Name those as "what I'd add next" in the interview.

If you know iOS: this is `NSCache` or `URLCache`, but **shared between all servers** and with explicit rules for when entries die. The hard part isn't storing things, it's deciding when a stored thing is no longer true.

## Time budget

Target is 60 minutes. Checkpoints marked "cut if short" can be described instead of built.

| Block | Minutes |
|:----------|:----------|
| Checkpoints 1-2 (setup + slow baseline) | 12 |
| Checkpoint 3 (cache-aside with Redis) | 13 |
| Checkpoint 4 (invalidation) | 10 |
| Checkpoint 5 (stampede and penetration) | 13 |
| Checkpoint 6 (metrics, cut if short) | 5 |
| Checkpoint 7 (tests) | 7 |

## Proposed checkpoints

| #  | Checkpoint  | Key idea  | Cut if short? |
|:----------|:----------|:----------|:----------|
| 1    | Project setup, Postgres + Redis in docker-compose, `Product` entity    | Two infrastructure pieces, both started by one command    | No    |
| 2    | Slow baseline: `GET /api/products/{id}` without a cache    | Measure first. No number, no optimisation    | No    |
| 3    | Cache-aside with `@Cacheable`, Redis and a TTL    | Read cache, then DB, then store. Every entry expires    | No    |
| 4    | Invalidation: update and delete    | "There are only two hard things in computer science": this is one of them    | No    |
| 5    | The traps: stampede and penetration    | `sync = true`, and caching "not found" briefly    | No    |
| 6    | Hit and miss metrics with Actuator    | Prove the hit ratio instead of guessing    | Yes    |
| 7    | Integration tests    | Prove the cache is used, invalidated, and doesn't serve deleted data    | Partly (keep 2 tests)    |

The design choices are explained as we reach each checkpoint. The main ones: cache-aside versus write-through versus write-behind, TTL versus explicit eviction, Redis versus an in-process cache, and what eviction policy Redis uses when memory is full.

## Domain model and API contract

Agree on this first, so every checkpoint builds toward the same target.

```
product(id, name, price, description, updated_at)
```

| Method | Path | Result |
|:----------|:----------|:----------|
| GET    | /api/products/{id}      | 200, or 404 if missing. **Cached** |
| GET    | /api/products           | 200, list. Cached only if you keep the "cut if short" part of Checkpoint 4 |
| POST   | /api/products           | 201 |
| PUT    | /api/products/{id}      | 200, updates and refreshes the cache |
| DELETE | /api/products/{id}      | 204, removes from DB and cache |

Error format: `ProblemDetail` (RFC 9457), same as your other projects.

## Decisions to confirm before Checkpoint 1

I'll use these defaults unless you say otherwise.

| Question | Default | Why |
|:----------|:----------|:----------|
| Build tool and Java | Maven, Java 21 | Your stated choice |
| Artifact name | `caching-demo` | You said you'd pick it. Tell me if it differs and I'll adjust the package name |
| Package | `com.meet.caching` | Matches your naming |
| Database | Postgres 16 in docker-compose | Same as your other projects, and realistic |
| Cache | Redis 7 in the same docker-compose | The standard answer: shared by all app instances, supports TTL |
| Schema management | `ddl-auto=update` plus a seed `CommandLineRunner` | The schema isn't the point of this project, so skip Flyway |
| Constructors | Hand-written, no `@RequiredArgsConstructor`, no Lombok | Your stated preference |
| What we cache | A response DTO, never the JPA entity | Entities carry Hibernate proxies and lazy state that serialise badly |

### Spring Initializr selections

- Project: Maven, Language: Java, Java 21, Packaging: Jar
- Group: `com.meet`, Artifact: `caching-demo`

Dependencies:

| Dependency (name in Initializr) | Why we need it |
|:----------|:----------|
| Spring Web | REST controllers |
| Spring Data JPA | Talk to Postgres |
| PostgreSQL Driver | JDBC driver |
| Spring Data Redis (Access+Driver) | Redis client. Spring Boot picks Lettuce by default |
| Spring Cache Abstraction | `@Cacheable` and friends |
| Validation | `@NotBlank`, `@Positive` on request bodies |
| Spring Boot Actuator | Cache metrics in Checkpoint 6 |

For tests we add Testcontainers in Checkpoint 7 by hand (Initializr also lists it, you can tick it now: **Testcontainers**).

> **One thing to flag:** Initializr defaults to the newest Spring Boot version. The Redis JSON serializer class names changed between Spring Boot 3.x and 4.x (Jackson 2 versus Jackson 3). Tell me the Boot version in your `pom.xml` after you generate the project and I'll give you the exact class names in Checkpoint 3.

## Checkpoint 1: Setup, Postgres, Redis and the entity

Builds on: nothing yet.

What we'll do
1. Generate the project with the dependencies above and unzip it.
2. Add `docker-compose.yml` with Postgres (port 5433, like your other projects) and Redis (port 6379).
3. Fill `application.properties`: datasource, `ddl-auto=update`, `spring.data.redis.host/port`, `spring.cache.type=redis`.
4. Package layout: `controller`, `service`, `model`, `repository`, `dto`, `exception`, `config`.
5. Create the `Product` entity, `ProductRepository`, and a seed runner that inserts a few products on first start.
6. Run the app and confirm it connects to both.

Design decisions
1. **Why Redis and not a `HashMap` or Caffeine?** An in-process cache is fastest (no network), but each app instance has its own copy. With 3 instances, an update on instance A leaves B and C serving old data. Redis is one shared copy. The cost is a network hop (about 1 ms) and one more thing that can go down. In the interview, say you'd combine both for extreme read loads (local L1 plus Redis L2), then explain why you didn't here.
2. **Why `ddl-auto=update` here?** Unlike a soft-delete project, the schema isn't the lesson. Say you'd use Flyway in production.

Verify

| Test | Expected |
|:----------|:----------|
| `docker compose up -d`, then start the app | App starts with no connection errors |
| `docker exec -it <redis> redis-cli ping` | `PONG` |
| psql: `select count(*) from product` | The seeded rows |

## Checkpoint 2: The slow baseline

Builds on: working app and DB from Checkpoint 1.

What we'll do
1. Create `ProductService.getById(id)` that reads from the repository and throws `ProductNotFoundException` if missing.
2. Create `ProductController` with `GET /api/products/{id}` returning a `ProductResponse` DTO (a Java `record`).
3. Add a deliberate `Thread.sleep(300)` inside the service with a comment "simulates an expensive query or downstream call".
4. Log how long each call takes.
5. Add `GlobalExceptionHandler` with a 404 mapping.

Design decisions
1. **Why fake slowness?** On your laptop a primary-key lookup takes 2 ms, and a cache would look pointless. Real reasons a read is slow: joins across tables, aggregations, a call to another service, a rate-limited third-party API. The sleep stands in for those.
2. **What is "frequently accessed data"?** The question in the interview has a hidden part: caching only pays off when data is **read much more than it's written**, **expensive to compute**, and **tolerant of being slightly stale**. A product page fits. A bank balance does not. Say this first.
3. **DTO, not entity.** The service returns `ProductResponse`. This is what we'll store in Redis, and it keeps the cached shape independent from the table.

Verify

| Test | Expected |
|:----------|:----------|
| GET `/api/products/1` three times | About 300 ms each. Note the numbers |
| GET `/api/products/999` | 404 `ProblemDetail` |

## Checkpoint 3: Cache-aside with Redis and a TTL

Builds on: slow baseline with known timings.

What we'll do
1. Add `@EnableCaching` on a `CacheConfig` class in `config`.
2. Define a `RedisCacheManager` bean with a default TTL (for example 10 minutes), a key prefix and a JSON value serializer.
3. Put `@Cacheable(cacheNames = "products", key = "#id")` on `getById`.
4. Look inside Redis with `redis-cli` to see the stored key, value and TTL.

The core of the idea:

```java
@Cacheable(cacheNames = "products", key = "#id")
public ProductResponse getById(Long id) { ... }
```

Design decisions
1. **What `@Cacheable` actually does (cache-aside).** Spring wraps the method in a proxy. On a call it builds the key, asks Redis, and returns the stored value on a hit without running your method. On a miss it runs the method, stores the result, and returns it. Your code never mentions Redis, which is the point of the abstraction. You can swap Redis for Caffeine by changing config only.
2. **Cache-aside vs write-through vs write-behind.**

   | Pattern | How it works | Good for | Risk |
   |:----------|:----------|:----------|:----------|
   | Cache-aside (our choice) | App reads cache, falls back to DB, fills cache | Read-heavy, simplest, cache failure doesn't break writes | First read is slow, data can be stale until evicted |
   | Write-through | Every write goes to cache and DB together | Reads right after writes must be fresh | Slower writes, caches data that may never be read |
   | Write-behind | Write to cache, flush to DB later | Very write-heavy workloads | Data loss if the cache dies before flushing |

3. **Always set a TTL.** If invalidation code has a bug or a code path forgets to evict, the TTL caps how long wrong data can live. A cache without TTL is a bug waiting for a deploy. Choose the TTL from the business: "a price may be at most 10 minutes stale" is a requirement you can say out loud.
4. **Key design.** Use a readable prefix, for example `products::42`. A version in the prefix (`v1`) lets you invalidate everything after a format change by bumping it. Never build keys from user input without thinking about collisions.
5. **Serialization is where beginners lose an hour.** Java's default serializer produces unreadable binary and breaks when a class changes. Use JSON so you can read it in `redis-cli`. Pitfalls: Java `record`s are final classes and some "store the class name in the JSON" settings choke on them, so prefer a serializer typed to `ProductResponse` for this cache. Dates need Jackson's `JavaTimeModule`.
6. **Proxy gotcha (same as `@Transactional`).** `@Cacheable` only works when the call comes **from another bean**. If `ProductService` calls its own `getById` internally, the cache is skipped. This is the number-one "why isn't my cache working" question.

Verify

| Test | Expected |
|:----------|:----------|
| First GET `/api/products/1` | About 300 ms (miss) |
| Second GET | A few ms (hit) |
| `redis-cli keys '*'` | A key for product 1 |
| `redis-cli ttl <key>` | Counts down from your TTL |
| `redis-cli get <key>` | Readable JSON |

## Checkpoint 4: Invalidation on update and delete

Builds on: reads are cached.

What we'll do
1. Add `POST`, `PUT` and `DELETE` endpoints and service methods.
2. `PUT`: use `@CachePut` so the cache holds the new value right after the write.
3. `DELETE`: use `@CacheEvict` so the next read goes to the DB and gets 404.
4. Show the bug first: update a product *without* eviction, read it, and see the old price. Then fix it.
5. (Cut if short) Cache `GET /api/products` as a single entry and evict it (`allEntries`) on any write.

```java
@CachePut(cacheNames = "products", key = "#id")
public ProductResponse update(Long id, UpdateProductRequest req) { ... }

@CacheEvict(cacheNames = "products", key = "#id")
public void delete(Long id) { ... }
```

Design decisions
1. **Evict vs update the cache on writes.** `@CacheEvict` is safer: the next read rebuilds from the DB, the source of truth. `@CachePut` saves one DB read, but if the method returns something slightly different from what a read returns, the cache and DB disagree. For this project use `@CachePut` on update (returns the same DTO) and `@CacheEvict` on delete. Say you would default to evict when unsure.
2. **Order of operations and the race.** The annotation runs *after* the method succeeds, and the DB transaction may commit *after* that. A reader in that gap can re-fill the cache with the old value. This is a real race and TTL is the safety net for it. Mention it. The strict fix is to evict after commit (`@TransactionalEventListener(phase = AFTER_COMMIT)`), which we won't build.
3. **List caches are harder.** One product update makes every cached list wrong. Either evict all list entries on any write (simple, what we do), or skip caching lists. This is why "cache only what you can invalidate" is a rule.
4. **TTL versus explicit invalidation.** TTL is simple and self-healing, but allows staleness up to the TTL. Explicit eviction is fresher, but every write path must remember it. Use both.
5. **Multiple services writing the same table.** If another service (or a SQL script) changes the table, your eviction code never runs. Mention a change-data-capture or an event (`product.updated` on Kafka) as the answer, and TTL as the backstop.

Verify

| Test | Expected |
|:----------|:----------|
| GET product 1, PUT a new price, GET again | New price returned |
| `redis-cli get <key>` after the PUT | JSON contains the new price |
| DELETE product 1, then GET it | 404, and the key is gone from Redis |
| Remove the annotation temporarily and repeat | Old price (this is the bug caching causes) |

## Checkpoint 5: The traps (stampede and penetration)

Builds on: cached reads with invalidation.

This is the checkpoint that separates a production answer from a tutorial answer. Each trap gets a demonstration first, then the fix.

| Trap | What goes wrong | Fix |
|:----------|:----------|:----------|
| 1. Cache stampede (thundering herd) | A popular key expires. 500 simultaneous requests all miss and all hit the DB at the same time. The DB falls over, which is the thing the cache was protecting | `@Cacheable(sync = true)`: only one thread per key rebuilds, the rest wait for its result. Mention TTL jitter and early refresh as the further steps |
| 2. Cache penetration | Requests for ids that don't exist (typos, attackers) are never cached, so every one hits the DB | Cache the "not found" result for a short TTL (30 s). Spring doesn't cache `null` by default, so decide how to represent "absent" |
| 3. Synchronised expiry (avalanche) | Thousands of keys loaded at the same time share a TTL, so they all expire together | Add random jitter to TTLs. Name it, no need to build it |
| 4. Stale data | Cache and DB disagree after a missed eviction or a race | TTL as the backstop, evict-on-write, and decide the maximum acceptable staleness |
| 5. Cache down | Redis is unreachable and every request throws a 500, so the cache made the system *less* reliable | A `CacheErrorHandler` that logs and falls back to the DB. A cache should be an optimisation, never a dependency for correctness |
| 6. Caching the wrong thing | Entities with lazy collections, per-user data, or secrets stored under a shared key | Cache DTOs only. If data depends on the user, put the user id in the key, or don't cache it |

What we'll build: traps 1, 2 and 5. Traps 3, 4 and 6 are explained, not built.

Design decisions
1. **How to cache "not found".** Spring skips `null` unless you allow it. A simple approach: have the service return `Optional`-like wrapper, or a small cache configuration with a shorter TTL for the "missing" case. We'll pick together when you get there, because the choice depends on your Boot version.
2. **`sync = true` limits.** It protects a single JVM only. Across 3 instances you can still get 3 simultaneous rebuilds, which is acceptable. For a truly hot key a distributed lock (Redis `SET NX`) is the next step, mention it.
3. **Failing open.** In an incident, a Redis outage should cost you latency, not availability. That's a senior-level sentence.

Verify

| Test | Expected |
|:----------|:----------|
| Fire 20 parallel GETs for a cold key (a small script or `xargs -P`) | The "slow query" log line appears **once**, not 20 times |
| GET a missing id twice | Second call skips the DB (check the log), then 404 |
| Stop Redis (`docker stop`), GET a product | 200 from the DB, with a warning in the log |

## Checkpoint 6: Hit and miss metrics (cut if short)

Builds on: working cache.

What we'll do
1. Enable Actuator endpoints `health` and `metrics`.
2. Enable cache statistics for the Redis cache manager.
3. Call a few endpoints, then read `cache.gets` with the tags `result=hit` and `result=miss`.
4. Optionally add an `X-Cache: HIT` or `MISS` response header.

Design decisions
1. **The hit ratio is the number that tells you whether the cache earns its cost.** `hits / (hits + misses)`. Below roughly 80% on a read-heavy workload, ask whether you're caching the right thing, the TTL is too short, or the keys are too varied.
2. **What else to watch:** Redis memory use, evictions, p99 latency of the cached endpoint versus the uncached one, and DB load before versus after.
3. **Redis memory and eviction.** Redis has finite memory. Configure `maxmemory` and `maxmemory-policy allkeys-lru` (evict the least recently used key when full) in `docker-compose.yml`. Without it, Redis either errors on writes or runs out of memory. Compare with LFU (least frequently used) in the interview.

Verify

| Test | Expected |
|:----------|:----------|
| `/actuator/metrics/cache.gets?tag=result:hit` | A count above 0 after repeated reads |
| `redis-cli config get maxmemory-policy` | `allkeys-lru` |

## Checkpoint 7: Integration tests

Builds on: everything above.

What we'll do
Write a few `@SpringBootTest` tests using Testcontainers (Postgres and Redis), or the docker-compose services. Use a spy or counter on the repository to see how many times the DB was actually called.

Design decisions
1. **Test the behaviour that is easy to break, not getters.** If you only have time for two, write these:
   1. Calling `getById` twice hits the repository **once** (the cache works).
   2. Update then read returns the **new** value, and delete then read returns 404 (invalidation works).
2. **A third test if time allows:** a missing id is looked up in the DB once, even when requested twice (penetration protection).
3. **Use real Redis.** An in-memory fake can pass tests while a serializer problem breaks production. Say this out loud.
4. **Clear caches between tests.** A leftover entry from one test makes the next one pass for the wrong reason.

Verify: `./mvnw test` is green.

## Definition of done

- [ ] The second read of the same product is served from Redis, with measured latency to show it.
- [ ] Every entry has a TTL, visible in `redis-cli ttl`.
- [ ] Updating or deleting a product never returns the old value on the next read.
- [ ] 20 parallel cold reads cause one DB query.
- [ ] A Redis outage degrades to slower reads, not errors.
- [ ] Two tests prove caching and invalidation.

## Interview talk track

Points to say out loud while building, because they show judgment:

1. **Should we cache this at all?** Read-heavy, expensive, tolerant of some staleness. Caching adds complexity and a second source of truth. Measure first, which is why Checkpoint 2 comes before Checkpoint 3.
2. **Where can the cache live?** Client (browser, CDN, `Cache-Control` headers), in-process (Caffeine), distributed (Redis), or the database's own buffer. Pick by how stale you can be and how many instances you have. For static or public data a CDN plus HTTP caching beats everything.
3. **Pattern choice.** Cache-aside as the default, and why not write-through or write-behind (see the table in Checkpoint 3).
4. **Invalidation.** TTL plus evict-on-write, and the honest admission that races exist and TTL is what saves you.
5. **Failure modes.** Stampede, penetration, avalanche, cache down. Naming all four with a fix each is what most candidates don't do.
6. **Eviction policy.** LRU versus LFU versus TTL-only, and what happens when memory is full.
7. **Scaling it.** One Redis becomes a primary with replicas (read scaling and failover), then a cluster with sharding by key. Hot keys can overload a single shard, so add a local L1 cache for them.
8. **Consistency.** A cache is eventually consistent by nature. Say the maximum staleness you accept, in seconds, as a product decision.
9. **Security.** Never cache per-user or secret data under a shared key. Don't put PII in Redis without thinking about who can read it.

## Stretch goals (only if there's time left)

| Idea | What it shows |
|:----------|:----------|
| TTL jitter (random ±10%) | Avoiding avalanche |
| Caffeine as L1 in front of Redis | Two-level caching |
| Distributed lock with `SET NX` for hot keys | Stampede across instances |
| Evict after commit with `@TransactionalEventListener` | Closing the update race |
| Publish `product.updated` to Kafka so other services evict | Cross-service invalidation (pattern from `kafka-error-handling-demo`) |
| HTTP caching with `ETag` and `Cache-Control` | Caching on the client side, for free |
| Refresh-ahead: reload a hot key shortly before it expires | No cold read for popular keys |

## Common mistakes to avoid

- Calling a `@Cacheable` method from another method in the same class (the proxy is skipped).
- Caching with no TTL.
- Caching JPA entities instead of DTOs.
- Forgetting to evict on one of the write paths (update, delete, bulk import, admin script).
- Treating the cache as the source of truth, or letting a Redis outage return errors.
- Building cache keys that ignore a parameter that changes the result (for example a `currency` or user id).
- Testing with a fake cache, then shipping with real Redis and a serializer that fails.
- Caching before measuring, and never checking the hit ratio afterwards.
