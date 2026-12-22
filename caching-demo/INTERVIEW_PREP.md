# Interview prep: "How would you implement caching for frequently accessed data?"

Based on this project: a product catalog, Spring Boot 4.2.1, Redis (cache-aside), Postgres, Lettuce.
Everything marked **(measured)** is a number we saw ourselves while building it. Quote those, they sound like experience, not memorised theory.

## How to use this file

1. Read a question. **Don't scroll to the answer key.** Say your answer out loud or write it in 3 to 5 sentences.
2. Open the matching answer in Part 3 and tick every **Must mention** point you covered.
3. Anything you missed goes on a list. Retry those questions tomorrow.
4. Part 1 (scenarios) is the hard part. Part 2 (quiz) is quick recall. Do Part 2 first if you're short on time.

Time boxes: scenarios, 3 to 4 minutes each. Quiz, 30 to 60 seconds each.

---

# Part 1: Scenario-based questions (hard)

### S1. The customer sees the old price

A product's price was changed from 129.99 to 99.00 in your admin tool. Support says a customer still saw 129.99 for several seconds after the change, and for a different customer for several minutes. Your cache is cache-aside with Redis. List every way this can happen, and tell me which ones you can fix and which you accept.

### S2. The hot key expires

It's a big sale. One product is requested 2,000 times per second. Its cache entry expires, and a minute later the database CPU is at 100% and the API is timing out. Walk me through what happened, how you'd prove it, and how you'd fix it.

### S3. "We already turned on `sync = true`"

A teammate says, "We're protected from stampedes, I added `sync = true` to `@Cacheable`." You're not sure. What do you check, and what could be wrong?

### S4. Random ids flooding the cache

Someone scripts a loop that requests `/api/products/{random id}` a million times. All of them are 404s. What does your system do today, what's the damage, and what would you add?

### S5. Redis dies at peak traffic

Redis becomes unreachable at your busiest hour. What does your service do, step by step? Is "fail open" enough? What will break next?

### S6. Redis comes back, and deleted products return

Redis was down for 10 minutes. During that time an admin deleted 50 products. After Redis is back, customers can open those 50 deleted products. Why, and how long does it last? What do you do?

### S7. The dashboard says 56%

Your dashboard shows a cache hit ratio of 56%, but you sent 7 requests in a test: 5 hits and 2 cold loads, so you expected about 71%. Which is right, and why do the numbers differ?

### S8. Redis memory is full

You set no memory limit and Redis got killed by the operating system. Now you must set one. Which settings do you choose, why, and what does each policy do to your application when memory runs out?

### S9. A nightly job updates prices with SQL

A batch job updates 100,000 product prices directly in Postgres at 2 a.m., bypassing your service. The website shows old prices in the morning. How do you fix it? Give a cheap option and a robust one.

### S10. Rolling deployment changes the cached shape

Version 2 of your app adds a field to `ProductResponse`. You deploy with a rolling update, so for ten minutes v1 and v2 instances share the same Redis. What can go wrong, and how does the key design help?

### S11. Should we cache the product list too?

A product manager asks you to cache `GET /api/products?category=shoes&page=2`. What are the problems, and would you do it?

### S12. "How do you know the cache works?"

The interviewer asks how you proved it works, and why you didn't use H2 or a mocked cache. Describe your tests, and tell me about a time a test was flaky and what it taught you.

### S13. Why no `@Transactional` on `update`?

Most Spring code puts `@Transactional` on the service method that writes. You deliberately didn't on `update`. Defend or attack that decision.

### S14. Scale it 100 times

Traffic grows 100 times. A single Redis can't keep up, and one product is so hot that a single Redis node is overloaded by it alone. How do you evolve this design?

---

# Part 2: Quiz questions (quick recall)

**Q1.** What is cache-aside? How is it different from write-through and write-behind, and what risk does each carry?

**Q2.** You evict the cache on every update and delete. Why do you still put a TTL on every entry?

**Q3.** Why do we cache `ProductResponse` (a DTO) and not the `Product` entity?

**Q4.** A method in `ProductService` calls `this.findById(id)`. The `@Cacheable` annotation on `findById` does nothing. Why?

**Q5.** `@CachePut` or `@CacheEvict` on an update: which is the safer default and why? When did we use each, and why?

**Q6.** Name three cache failure modes (stampede, penetration, avalanche). For each, say what happens and give one fix.

**Q7.** What is the difference between `allkeys-lru`, `allkeys-lfu` and `noeviction`? Why did we choose `allkeys-` and not `volatile-`?

**Q8.** Why does every cache key start with `v1:`?

**Q9.** Why do the tests use a real Redis in a container instead of a mock or an embedded fake?

**Q10.** What is a good cache hit ratio, and what is the formula we had to use in this project instead of the textbook one?

**Q11.** What does "fail open" mean for a cache, and how did we implement it?

**Q12.** How do we cache "product not found" in Spring, and what problem does that create when the product is created later?

### Recall drill (write from memory, no peeking, 10 minutes)

1. The `CacheConfig` bean: TTL, prefix, JSON serializer, locking writer, statistics.
2. The three annotations on `ProductService`: `@Cacheable` (with `sync`), `@CachePut`, `@CacheEvict`, with their keys.
3. The `CacheErrorHandler` class: which four methods, and what each does.
4. One test: spy on the repository, read twice, verify one lookup.

---

# Part 3: Answer key

**Stop. Only read this after you've tried the questions.**

## Scenario answers

### S1. The customer sees the old price

**Must mention:**
- **Async cache writes (measured).** With Lettuce, `@CachePut` and `@CacheEvict` are non-blocking. The method returns before Redis has run the write. In a tight loop, 24 of 100 immediate re-reads after an update returned the old price, and 23 of 150 after a delete still showed the product. Every one was right within 300 ms. This explains "a few seconds".
- **Reader/writer race.** A slow reader loaded the old row, then a writer updated and refreshed the cache, then the slow reader stored its old value. The old value now lives until the TTL. A version number or evict-after-commit reduces this.
- **Cache updated before the commit.** If the cache update happens before the database commit, a reader can reload the old row and overwrite it. We avoided `@Transactional` on `update` so the commit finishes first.
- **Writers that bypass the app** (SQL script, another service, import job). The eviction code never runs.
- **The TTL (10 minutes) is the upper bound.** That explains "several minutes" for the second customer.
- **What you fix and what you accept:** fix by evict-after-commit, events or change data capture for outside writers, and a blocking `evictIfPresent` where read-your-writes matters. Accept a few milliseconds of staleness for a catalog, and say the maximum staleness out loud as a business decision.

### S2. The hot key expires

**Must mention:**
- This is a **stampede**: all concurrent requests miss together and each runs the slow query. The database is hit by exactly the load the cache was protecting it from.
- Prove it: DB connections and CPU spike at the expiry time, and the same `SELECT` appears many times in the logs at once. In our project, 20 parallel cold reads produced **20** database reads **(measured)**.
- Fixes: `@Cacheable(sync = true)` together with the **locking** Redis cache writer. With both, 20 parallel reads produced **1** database read **(measured)**.
- Further steps: add random jitter to TTLs, refresh a hot key shortly before it expires, a per-key distributed lock, or serving a slightly stale value while one request refreshes it.
- Trade-off of our fix: the lock key is built from the cache name only, so cold loads of different products may queue behind each other. We didn't measure that cost.

### S3. "We already turned on `sync = true`"

**Must mention:**
- **No, not by itself.** With the default non-locking Redis cache writer, `sync = true` did **not** stop the stampede. We measured 20 database reads for 20 parallel requests **(measured)**.
- You need the **locking writer** (`RedisCacheWriter.lockingRedisCacheWriter(...)`). With it we measured 1 database read.
- Don't trust an annotation, **measure it**: write a test with parallel callers, count database calls with a spy, and check that it fails when you remove the locking writer. We did exactly that, and the test failed with "wanted 1 time, but was 10 times".
- Honest limit: we tested a single app instance. The lock lives in Redis, so it should work across instances, but we didn't test that.

### S4. Random ids flooding the cache

**Must mention:**
- **Penetration:** ids that don't exist are never cached by default, because Spring doesn't cache a thrown exception, so every request hits the database. Our fix: the service returns `Optional`, and Spring caches `Optional.empty()` as a null marker. The second request for the same missing id costs a few milliseconds instead of 300 ms **(measured: 0.33 s then 6 ms)**.
- **New problem:** a million different random ids create a million marker entries. They expire (10 minutes), and the Redis memory limit with LRU eviction bounds the damage.
- **Real defenses we didn't build:** rate limiting per client, validating the id range, a Bloom filter in front of the cache.
- **The TTL for markers is the same 10 minutes**, because the TTL function can't tell markers from real values in the `sync` path (it receives `null`). A shorter marker TTL (30 to 60 seconds) would need manual cache calls.
- **Heal:** if the id is later created, `@CachePut` on `create` (key `#result.id`) replaces the marker. Otherwise the new product would 404 for up to 10 minutes.

### S5. Redis dies at peak traffic

**Must mention:**
- **What we built:** a `CacheErrorHandler` that logs a warning and lets the request fall back to the database. We saw `GET` return 200 from the database with one `Cache GET failed ... falling back to DB` warning. A cache is an optimisation, never a dependency for correctness.
- **What breaks next:** every request now misses. With a 300 ms query and no cache, the **database takes the full load**. That is a second stampede, caused by the outage itself.
- **Also:** each request first waits for a failed connection attempt (our first call took about 1.1 s, which includes JVM warm-up).
- **What to add (not built):** a circuit breaker so you stop trying Redis for a while, load shedding or rate limiting to protect the database, connection and command timeouts that are short, and possibly a small in-process cache in front for the hottest items.
- **Writes during the outage** can't evict, which is S6.

### S6. Redis comes back, and deleted products return

**Must mention:**
- During the outage, `@CacheEvict` failed (and was swallowed by the error handler). If Redis comes back **with its data intact**, the old entries are still there, so deleted products are still served.
- It lasts **until the TTL** (up to 10 minutes). That is why every entry must have a TTL.
- Options: flush the cache after a long outage (cheap, then the database takes a burst), shorter TTLs for data where deletion matters, versioned prefix (`v1:` to `v2:`) to invalidate everything at once without flushing, or publish deletes as events and replay them.
- Say the trade-off: a safe-delete requirement (legal, compliance) must not depend on a cache eviction.

### S7. The dashboard says 56%

**Must mention:**
- **The counter double-counts misses (measured):** one cold read adds **2** misses, one warm read adds 1 hit. So 5 hits and 2 cold loads show up as 5 hits and 4 misses, and the textbook `hits / (hits + misses)` gives 5/9 = 56%.
- The **true** ratio is 5/7 = 71%.
- Likely cause: the locking writer checks the cache, takes the lock, then checks again (double-checked locking), and both checks are counted. We measured the doubling but didn't dig into the cause.
- **Correct formula for this configuration:** `hits / (hits + misses / 2)`.
- Good habit to mention: you validated the metric with a known number of requests before trusting a dashboard.

### S8. Redis memory is full

**Must mention:**
- Set `maxmemory` (we used 64 MB) and a policy. Without them Redis grows until the operating system kills it.
- **`allkeys-lru`:** drops the least recently used key. Safe for cache-aside, because an evicted key is just a miss. In our test (2 MB limit, 30,000 writes): all writes accepted, about 24,600 keys evicted **(measured)**.
- **`noeviction` (the default):** Redis rejects writes with `OOM command not allowed`. In the same test about 24,400 writes were rejected **(measured)**. Our error handler logs them and the app keeps serving from the database, but the cache stops filling, which is a silent slowdown.
- **`allkeys-lfu`:** drops the least frequently used key. Better when a few keys are always hot and others are one-off bursts.
- **`allkeys-` vs `volatile-`:** `volatile-` only evicts keys that have a TTL. One key written without a TTL can never be evicted and you eventually hit the out-of-memory case.
- Redis LRU is approximate (it samples keys).

### S9. A nightly job updates prices with SQL

**Must mention:**
- The eviction code lives in your service, so it never runs. The TTL is the backstop, and it is the only protection by default.
- **Cheap options:** have the job call an internal endpoint or the same service method so evictions run; or run a `DEL` by key prefix after the job; or bump the key prefix (`v1:` to `v2:`) after the job.
- **Robust options:** publish a `product.updated` event (for example on Kafka) from the job and have every instance evict; or **change data capture** from the database log (for example Debezium) feeding evictions; or Redis pub/sub for cross-instance invalidation.
- **Say the trade-off:** more moving parts, but it fixes the whole class of "writer I forgot about".

### S10. Rolling deployment changes the cached shape

**Must mention:**
- v1 and v2 write different JSON shapes to the same keys. A v1 instance may fail to read a v2 entry, or v2 may read an entry missing the new field.
- **The key prefix is a version.** v2 uses `v2:products::...`, so the two versions never read each other's entries. Cost: v2 starts with a cold cache, so expect a burst of database load (plan for it, or warm the cache).
- The `CacheErrorHandler` softens a deserialization failure into a miss, so the request falls back to the database instead of failing.
- Additive, backward-compatible changes (a new optional field) can sometimes share the prefix, but only if both versions tolerate unknown or missing fields.
- Don't store Java-serialised binary: it breaks on class changes. We store typed JSON.

### S11. Should we cache the product list too?

**Must mention:**
- **Key design:** every parameter that changes the result (`category`, `page`, `size`, sort) must be in the key, or users get the wrong list.
- **Invalidation is the hard part:** any create, update or delete of any product can make many cached lists wrong. Options: evict all list entries on any write (simple, low hit ratio), or accept staleness with a short TTL.
- **Serialization:** needs a typed serializer for a `List` of DTOs.
- **Size:** many parameter combinations means many entries that are rarely reused.
- **Rule:** cache only what you can reliably invalidate. We didn't build it. A short TTL list cache (30 to 60 seconds) is a reasonable choice if the business accepts it.

### S12. "How do you know the cache works?"

**Must mention:**
- **Real Postgres and Redis in Testcontainers** (random ports, never your dev database). An embedded or fake Redis can pass while a real serializer problem breaks production.
- Tests **count real database calls** using a Mockito spy on the repository. Five tests: second read cached, update visible, delete evicts, missing id looked up once, 10 parallel cold reads cause 1 database call.
- **Mutation check:** we broke the cache on purpose and confirmed the tests failed (removing `@Cacheable` failed 3 tests, removing `@CachePut` and `@CacheEvict` failed 2, the non-locking writer failed the parallel test). A test that can't fail proves nothing.
- **The flaky test story (measured):** a delete test failed about 1 run in 6, because Lettuce makes `@CacheEvict` non-blocking. We confirmed it with a stress loop (23 of 150) and a trace of Redis commands (the `GET` arrived 0.2 ms before the `UNLINK`). We changed the assertions to wait for the eviction (Awaitility), and the lesson went into the design as "eventual consistency, with the TTL as the backstop".

### S13. Why no `@Transactional` on `update`?

**Must mention:**
- Each repository call commits on its own, so the database commit finishes **before** the method returns and before Spring updates the cache.
- With one big transaction, the cache update could run **before** the commit. A reader could then miss, load the old row, and re-cache it. The cache would be stale until the TTL.
- **Counter-arguments:** without a transaction, the read and the save are two separate transactions, so two concurrent updates can overwrite each other (lost update). Optimistic locking with `@Version` fixes that.
- **The strict fix:** keep `@Transactional` and evict after commit with `@TransactionalEventListener(phase = AFTER_COMMIT)`. We didn't build it.
- Also be honest: even after the commit, the cache write is asynchronous (S1), so the window is small but not zero.

### S14. Scale it 100 times

**Must mention:**
- **Redis:** one primary with replicas (read scaling, failover), then **Redis Cluster** with sharding by key.
- **Hot key problem:** sharding doesn't help when one key is hot, because it still lives on one node. Add a small **in-process (L1) cache** such as Caffeine with a very short TTL in front of Redis, or replicate the hot key under several names.
- **L1 downside:** each instance holds its own copy, so invalidation needs cross-instance messaging, or a short TTL.
- **Other levers:** HTTP caching and a CDN for public data (`Cache-Control`, `ETag`), which removes requests before they reach you; a read replica for the database; precomputing expensive results.
- **Monitoring:** hit ratio, evictions, Redis memory and latency, database load before and after.

---

## Quiz answers

**Q1.** Cache-aside: the app reads the cache, on a miss reads the database, then stores the result. Write-through: every write goes to cache and database together (fresh reads, slower writes, caches data nobody reads). Write-behind: write to cache first and flush to the database later (fast writes, data loss if the cache dies first). Cache-aside is the simplest and a cache failure doesn't corrupt writes; the price is a slow first read and possible staleness.

**Q2.** Eviction depends on every write path remembering it, and it can fail (Redis down, async write lost, writer that bypasses the app, race). The TTL caps how long wrong data can live. Say it as a business sentence: "a price may be at most 10 minutes stale".

**Q3.** The entity carries Hibernate state (proxies, lazy fields) that serialises badly and ties the cached format to the table. A flat DTO (a record) serialises cleanly to JSON and lets the cached shape evolve separately.

**Q4.** `@Cacheable` works through a Spring proxy around the bean. A call from another bean goes through the proxy. A call to `this.findById(...)` goes straight to the object, skipping the proxy. `@Transactional` has the same limit. Fix: call from another bean, or restructure.

**Q5.** `@CacheEvict` is the safer default: the next read rebuilds from the database, the source of truth. `@CachePut` saves one database read but can store a value that differs from what a normal read would return. We used `@CachePut` on `update` (it returns exactly the read shape), `@CacheEvict` on `delete` (nothing to store), and `@CachePut` on `create` to replace a cached "not found" marker.

**Q6.** Stampede: a popular key expires and many requests rebuild it at once; fix: `sync = true` plus the locking writer, jitter, refresh-ahead. Penetration: requests for keys that don't exist always reach the database; fix: cache the "not found" result, rate limit, Bloom filter. Avalanche: many keys expire at the same moment because they share a TTL; fix: random jitter on TTLs.

**Q7.** `allkeys-lru` evicts the least recently used key. `allkeys-lfu` evicts the least frequently used key. `noeviction` rejects writes when memory is full (`OOM command not allowed`). We chose `allkeys-` because `volatile-` only evicts keys with a TTL, so a single key without one could fill memory permanently.

**Q8.** It's a format version. If `ProductResponse` changes shape, bump to `v2` and the old entries are never read again (also protects rolling deployments), instead of failing to deserialize or being served in the wrong shape.

**Q9.** A mock or an embedded fake can't catch real problems: serializer errors, TTL behaviour, locking behaviour, async writes. Our flaky test only appeared against a real Redis. Real Postgres matters too (production database behaviour). Cost: about 30 seconds per run and Docker required.

**Q10.** On a read-heavy workload, below roughly 80% means you should ask whether the TTL is too short, keys too varied, or you're caching the wrong thing. In this project each cold read counts as two misses with the locking writer, so we use `hits / (hits + misses / 2)` instead of `hits / (hits + misses)`.

**Q11.** A cache should speed things up, never be required for correctness. If Redis fails, the request falls back to the database instead of returning a 500. We implemented a `CachingConfigurer` with a `CacheErrorHandler` that logs a warning for failed get, put, evict and clear and swallows the exception. Remaining risk: the database takes the whole load, so add a circuit breaker.

**Q12.** The cached method returns `Optional<ProductResponse>`. Spring caches `Optional.empty()` as a null marker, so a repeated lookup is served from Redis (measured: 0.33 s then 6 ms). The marker has the same TTL as everything else. If someone asked for id 6 before it existed and it is created later, `GET` would return 404 for up to 10 minutes. We fixed our own creates with `@CachePut(key = "#result.id")`. Writers that bypass the app are left to the TTL.

---

## Be careful what you claim

Things we **did not verify**. Don't present these as facts in an interview.

- That the locking writer's lock works **across several app instances** (single instance only).
- How much the **cache-wide lock** slows cold loads of *different* products (the lock key uses only the cache name).
- What a **`PUT` logs** when Redis is down (it returned 200, we didn't confirm a cache warning).
- Behaviour with `.enableStatistics()` **turned off**.
- The **cause** of the doubled miss counter (we measured it; double-checked locking is the likely reason).

Things we **did not build** (say "I'd add"): TTL jitter, a Bloom filter, a circuit breaker, a per-key lock, evict-after-commit, `@Version` optimistic locking, an in-process L1 cache, list caching, a shorter TTL for "not found" markers.

## One-minute opening answer

"I'd use cache-aside with Redis: read the cache, fall back to the database, store the result with a TTL. I'd cache DTOs as JSON under a versioned key, evict or update on writes, and keep the TTL as a backstop for anything I miss. Then I'd protect against stampedes, missing keys and a Redis outage, set a memory limit with an eviction policy, and measure the hit ratio. I built this and measured it: with the default writer, 20 parallel cold reads hit the database 20 times, and with a locking writer once."
