# Checkpoint 5: The traps (stampede, missing ids, Redis down)

**Recap:** Checkpoint 4 made writes keep the cache honest, with `@CachePut` on update and `@CacheEvict` on delete. Reads are fast, and every entry has a TTL.

**Three things can still hurt you:**

| Trap        | What goes wrong today                                                                 |
| :---------- | :------------------------------------------------------------------------------------ |
| Stampede    | A popular key expires, 500 requests miss together, and all 500 hit Postgres           |
| Missing ids | `GET /api/products/999` is slow every time, because Spring doesn't cache a thrown 404 |
| Redis down  | Any Redis error becomes a 500, so the cache made the system *less* reliable           |

I haven't changed your project. Before writing this I built the whole checkpoint in a scratch copy under the scratchpad and ran it against your Postgres and Redis containers. It found two things that would have gone wrong from a tutorial or from memory:

1. **`sync = true` alone does not stop a stampede on your versions.** With the default cache writer, 20 parallel cold reads caused **20** database reads. With the *locking* writer, the same test caused **1**.
2. **You can't give "not found" entries a shorter TTL through the TTL function.** The code path used by `sync = true` calls the TTL function with a `null` value (I read it in the bytecode). So it can't tell a real product from a "missing" marker. We use one TTL and heal it another way (Step 2).

The scratch copy and its `scratch:` keys are cleaned up. Your files and your Redis are as you left them.

You'll touch these files:

| #   | File                                | Change                                                                                                |
| :-- | :---------------------------------- | :---------------------------------------------------------------------------------------------------- |
| 1   | `config/CacheConfig.java`           | Use the locking cache writer                                                                          |
| 2   | `service/ProductService.java`       | `getById` becomes `findById` returning `Optional`, add `sync = true`, and add `@CachePut` to `create` |
| 3   | `controller/ProductController.java` | Turn an empty `Optional` into the 404                                                                 |
| 4   | `config/CacheErrorConfig.java`      | New: fall back to the database when Redis fails                                                       |

## Step 1: Stampede protection

In `CacheConfig`, build the manager from a **locking writer**:

```java
import org.springframework.data.redis.cache.RedisCacheWriter;

// at the end of cacheManager(...):
RedisCacheWriter writer = RedisCacheWriter.lockingRedisCacheWriter(connectionFactory);

return RedisCacheManager
        .builder(writer)
        .cacheDefaults(defaults)
        .withCacheConfiguration(PRODUCTS_CACHE, productsConfig)
        .build();
```

The only change is `.builder(connectionFactory)` becoming `.builder(writer)`.

Why this works, in order:

1. **What a stampede is.** A key expires (or was never cached) and many requests arrive together. Each sees a miss, so each runs the slow query. The database is hit by exactly the load the cache was meant to absorb.
2. **`sync = true`** (added in Step 2) tells Spring "if several callers miss the same key, let one load it and give the others the result". That promise is only kept if the cache implementation can enforce it.
3. **The default Redis writer doesn't lock**, so it can't enforce it. That's why my test showed 20 reads. The locking writer takes a lock held in **Redis**, so the waiting callers see the first caller's value.
4. **Trade-off I didn't measure:** the lock key is built from the cache name only (I saw `createCacheLockKey(String name)` in the writer). So cold loads of *different* products may queue behind each other. For this project that's fine. In the interview, name it as the cost of simple locking, and the next step as a per-key lock (for example `SET key NX` with an expiry).
5. **Across app instances.** The lock lives in Redis, so it should hold across instances too, but I only tested one instance.

## Step 2: Missing ids

Today a missing id throws, and Spring never caches a thrown exception. The fix is to let the cached method return "nothing" and cache that.

**In `ProductService`:** rename `getById` to `findById`, return `Optional`, and add `sync = true`. The body shrinks, because the repository already returns an `Optional`:

```java
@Cacheable(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id", sync = true)
public Optional<ProductResponse> findById(Long id) {
    long start = System.nanoTime();

    Optional<ProductResponse> response = productRepository
            .findById(id)
            .map(ProductResponse::from);

    simulateSlowQuery();

    long tookMs = (System.nanoTime() - start) / 1_000_000;
    log.info("DB read for product {} took {} ms", id, tookMs);
    return response;
}
```

Also on `create`, add the healing annotation (more below):

```java
@CachePut(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#result.id")
public ProductResponse create(ProductRequest request) { ... }
```

**In `ProductController`:**

```java
@GetMapping("/{id}")
public ProductResponse getById(@PathVariable Long id) {
    return productService.findById(id)
            .orElseThrow(() -> new ProductNotFoundException(id));
}
```

Add the import for `ProductNotFoundException`. The service no longer throws for a missing product, so the controller does. `GlobalExceptionHandler` still turns the exception into the same 404 `ProblemDetail`.

What happens and why:

1. **Spring unwraps `Optional`.** It caches the contents. `Optional.empty()` is stored as a "null marker" and `Optional.of(x)` is stored as `x`. So `getById` for a missing id is slow **once**, then answered from Redis.
2. **How the marker looks in Redis.** It is not JSON. Spring writes a fixed binary marker for null, because the typed JSON serializer only handles real `ProductResponse` values. `redis-cli get` will show odd-looking bytes. That's expected.
3. **Same TTL as everything else (10 minutes).** I confirmed the "missing" key shows a TTL of about 591 seconds right after creation. A shorter TTL is better in principle (30 to 60 seconds is common), but the TTL function can't tell these entries apart (finding 2 above). Doing it properly means using the `Cache` object by hand. We skip that and say so.
4. **The "created later" problem.** If someone asks for id 6 before it exists, "missing" is cached. Then product 6 is created, and `GET /6` would return 404 for up to 10 minutes. That is why `create` gets `@CachePut` with `key = "#result.id"`: it overwrites the marker with the real product. `#result` means "the returned value". The same reasoning is why `delete` keeps its `@CacheEvict`.
5. **Writers that bypass the app** (a SQL script inserting product 6) still can't heal it. The TTL is the backstop, as before.
6. **The attack to mention.** Someone requests a million random ids, and you now store a million markers. Each expires, and Redis's memory limit with LRU eviction (Checkpoint 6) bounds the damage. The real defenses are rate limiting, validating the id range, or a Bloom filter in front. Name them, don't build them.

## Step 3: Redis down, fall back to the database

New file `config/CacheErrorConfig.java`:

```java
package com.sunbreathingcode.caching_demo.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CacheErrorConfig implements CachingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(CacheErrorConfig.class);

    @Override
    public CacheErrorHandler errorHandler() {
        return new CacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException e, Cache cache, Object key) {
                log.warn("Cache GET failed for {}::{} - falling back to DB: {}", cache.getName(), key, e.toString());
            }

            @Override
            public void handleCachePutError(RuntimeException e, Cache cache, Object key, Object value) {
                log.warn("Cache PUT failed for {}::{}: {}", cache.getName(), key, e.toString());
            }

            @Override
            public void handleCacheEvictError(RuntimeException e, Cache cache, Object key) {
                log.warn("Cache EVICT failed for {}::{}: {}", cache.getName(), key, e.toString());
            }

            @Override
            public void handleCacheClearError(RuntimeException e, Cache cache) {
                log.warn("Cache CLEAR failed for {}: {}", cache.getName(), e.toString());
            }
        };
    }
}
```

1. **What it does.** By default, a Redis exception inside a cache operation propagates and the request fails. This handler logs a warning and returns, so Spring treats a failed read as a miss and runs your method. **A cache is an optimisation, never a dependency for correctness.** That's the sentence to say in the interview.
2. **Why a separate class.** `CachingConfigurer` is the Spring hook for customising the caching infrastructure. Your `CacheConfig` already defines the cache manager bean, so a second class keeps each piece small.
3. **What I observed.** With Redis unreachable, `GET /api/products/3` returned **200** with the full body and one `Cache GET failed ... falling back to DB` warning. That first call took about 1.1 s, because it includes a connection attempt and JVM warm-up. A `PUT` and a `DELETE` of an unknown id returned 200 and 404 as normal. I did not confirm what the PUT logged, so check the log when you run the outage test below.
4. **A caveat to say out loud.** While Redis is down, writes can't evict. If Redis comes back with its data intact, it can hold old entries that were never evicted. The TTL is what repairs that, which is one more reason never to cache without one.
5. **What the handler does not solve.** Every request now waits for a failed connection attempt before falling back. Production systems add a circuit breaker so they stop trying for a while. Name it, don't build it.

## Traps we explain but don't build

| Trap                    | Idea                                                                                                                                   |
| :---------------------- | :------------------------------------------------------------------------------------------------------------------------------------- |
| Avalanche               | Many keys loaded together share a TTL and expire together. Add random jitter, for example ±10%, to each TTL                            |
| Stale data              | Missed eviction or a read/write race. TTL is the backstop, and you state the maximum staleness out loud                                |
| Caching the wrong thing | Per-user data under a shared key, lazy entities, secrets. Cache DTOs, and put the user id in the key if the result depends on the user |

## Verify

| Test                                                                                                                                                                                                         | Expected                                                                                         |
| :----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | :----------------------------------------------------------------------------------------------- |
| `docker compose exec redis redis-cli del "v1:products::2"`, then 20 parallel cold reads (command below)                                                                                                      | All 20 return 200, and the app log shows **one** `DB read for product 2` line                    |
| GET `/api/products/999` twice                                                                                                                                                                                | 404 both times. First about 0.3 s, second a few ms, with only one `DB read for product 999` line |
| `redis-cli keys '*'`, then `ttl "v1:products::999"`                                                                                                                                                          | The key exists, with a TTL close to 600                                                          |
| Find the next id: `docker compose exec postgres psql -U caching -d cachingdb -c "select last_value + 1 from product_id_seq;"`. GET that id (404, now cached as missing). POST a new product. GET the same id | 201 on the POST, then **200** on the GET. The marker was replaced, not served for 10 minutes     |
| DELETE that product, then GET it                                                                                                                                                                             | 404                                                                                              |
| `docker compose stop redis`, then GET any product                                                                                                                                                            | 200 from the database, with a `Cache GET failed` warning in the log                              |
| `docker compose start redis`, then GET again                                                                                                                                                                 | Back to normal, and the entry is cached again                                                    |

The parallel read command:

```bash
seq 1 20 | xargs -P 20 -I{} curl -s -o /dev/null -w "%{http_code} " localhost:8080/api/products/2
```

To count the log lines, search the console for `DB read for product 2`. If you see more than one line after a fresh `del`, check that you changed to the locking writer (`.builder(writer)`).

## Design decisions to remember

1. **Verify a guarantee before you rely on it.** `sync = true` reads as "single flight", but it only holds if the cache implementation enforces it. The 20-versus-1 result is a good thing to describe in the interview: you didn't trust the annotation, you measured it.
2. **Negative caching is a trade.** You save database load on missing keys, and you accept that a key created later may look missing until it's healed or expires. Evict or put on create is the standard heal.
3. **Fail open.** In an incident, a Redis outage should cost latency, not availability.
4. **Know the limits you chose.** One TTL for hits and misses, a cache-wide lock, no circuit breaker. Each is a stated trade-off, and each has a known next step.

## Likely problems

| Symptom                                      | Cause                                                                                                                   |
| :------------------------------------------- | :---------------------------------------------------------------------------------------------------------------------- |
| Still 20 `DB read` lines                     | The manager is still built with `builder(connectionFactory)`, or the key wasn't deleted before the test                 |
| 500 on `GET /api/products/999`               | The controller or service still throws or returns `null` instead of `Optional.empty()`                                  |
| Compile error calling `getById`              | Rename the call in the controller to `findById`, or keep the old method name if you prefer, the annotation doesn't care |
| `#result.id` fails on `create`               | The annotation is on a method that returns `void` or a different type. It must return `ProductResponse`                 |
| Cache errors still give a 500                | `CacheErrorConfig` isn't in a scanned package, or it isn't annotated `@Configuration`                                   |
| First call after restart is slow (about 1 s) | JVM warm-up. Ignore the first call                                                                                      |