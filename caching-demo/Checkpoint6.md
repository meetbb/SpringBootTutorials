# Checkpoint 6: Hit and miss metrics, and Redis memory limits

**Recap:** after Checkpoint 5 the cache survives stampedes, missing ids and a Redis outage. But you can't yet say how well it's working. This checkpoint gives you a measured hit ratio and a memory limit with an eviction policy. It's on the "cut if short" list, but it's about 5 minutes of work and gives you interview numbers. I haven't changed any of your files.

I ran all of this in a scratch copy first, against a temporary Redis and Postgres that I've since stopped. Your project, your containers and your Redis were not touched. Your containers weren't running when I checked (`docker compose ps` was empty), so start them yourself with `docker compose up -d`.

You'll make three small changes:

| #   | File                      | Change                                                 |
| :-- | :------------------------ | :----------------------------------------------------- |
| 1   | `config/CacheConfig.java` | Add `.enableStatistics()` to the cache manager builder |
| 2   | `application.properties`  | Expose the `metrics` endpoint                          |
| 3   | `docker-compose.yml`      | Give Redis a memory limit and an eviction policy       |

## Step 1: Turn on cache statistics

In `CacheConfig`, add one line before `.build()`:

```java
return RedisCacheManager
        .builder(writer)
        .cacheDefaults(defaults)
        .withCacheConfiguration(PRODUCTS_CACHE, productsConfig)
        .enableStatistics()
        .build();
```

Redis doesn't count hits and misses unless you ask it to, and this flag is the ask. Spring Boot's Actuator then finds the cache manager on its own and publishes the counts as metrics, so there's no other code. I did not test what happens without the flag.

## Step 2: Expose the metrics endpoint

Add to `application.properties`:

```properties
management.endpoints.web.exposure.include=health,metrics
```

Actuator hides most endpoints by default. This line lists the ones you allow over HTTP. Keep the list short, because endpoints like `env` can leak configuration.

## Step 3: Redis memory limit and eviction policy

Redis keeps data in RAM, and RAM is finite. Without a limit, Redis grows until the machine runs out of memory. Change the `redis` service in `docker-compose.yml`:

```yaml
  redis:
    image: redis:7
    command: redis-server --maxmemory 64mb --maxmemory-policy allkeys-lru
    ports:
      - "6379:6379"
```

Then recreate the container:

```bash
docker compose up -d
docker compose exec redis redis-cli config get maxmemory-policy
```

Recreating loses the cached entries, which is fine because they rebuild on demand.

1. **`allkeys-lru`** means: when memory is full, delete the least recently used key, whichever key it is. Redis does this approximately by sampling, not exactly.
2. **Why eviction is safe here.** An evicted key is just a miss. The next read goes to the database and refills it, which is exactly what cache-aside is built for. That's why Redis can throw away your data and you don't lose anything.
3. **The alternative `noeviction`** is the default. I tested both on a temporary Redis with a 2 MB limit and 30,000 writes:

   | Policy | Writes accepted | Writes rejected | Keys evicted |
   |:--|:--|:--|:--|
   | `allkeys-lru` | all 30,000 | 0 | about 24,600 |
   | `noeviction` | about 5,600 | about 24,400 (`OOM command not allowed`) | 0 |

   With `noeviction`, a full Redis stops accepting cache writes. Your `CacheErrorConfig` from Checkpoint 5 would log each failed write and keep serving from the database, so the app survives. But the cache stops filling, which is a silent slowdown.
4. **LRU versus LFU.** LRU (`allkeys-lru`) drops what hasn't been used for the longest time. LFU (`allkeys-lfu`) drops what's used least often. LFU is better when a few keys are always hot and others get one-off bursts of traffic. Say that you'd pick LFU for a catalog with a few best-sellers.
5. **Why `allkeys-` and not `volatile-`.** The `volatile-` policies only evict keys that have a TTL. All our keys have one, so it would work today. But one key written without a TTL would never be evictable, and eventually you'd hit the out-of-memory case. `allkeys-` has no such trap.

## Step 4: Read the numbers

Restart the app, then generate some traffic and read the counters:

```bash
for i in 1 2 3 4 5; do curl -s -o /dev/null localhost:8080/api/products/2; done
curl -s localhost:8080/actuator/metrics | tr ',' '\n' | grep cache
curl -s "localhost:8080/actuator/metrics/cache.gets?tag=result:hit"
curl -s "localhost:8080/actuator/metrics/cache.gets?tag=result:miss"
curl -s localhost:8080/actuator/metrics/cache.puts
```

The four cache metrics you should see:

| Metric                | Meaning                                                                                |
| :-------------------- | :------------------------------------------------------------------------------------- |
| `cache.gets`          | Reads from the cache. Tag `result` is `hit` or `miss`                                  |
| `cache.puts`          | Entries written                                                                        |
| `cache.removals`      | Entries evicted by your `@CacheEvict`                                                  |
| `cache.lock.duration` | Time spent waiting on the cache lock (this is the Checkpoint 5 trade-off made visible) |

### The number you'll get wrong

**One cold read counts as two misses.** I measured it one request at a time:

| Request             | hit        | miss       |
| :------------------ | :--------- | :--------- |
| before              | 5          | 4          |
| 1 cold read of id 3 | 5          | **6** (+2) |
| 1 warm read of id 3 | **6** (+1) | 6          |
| 2nd warm read       | **7** (+1) | 6          |

I measured the doubling but didn't dig into the cause. The likely reason is the locking writer from Checkpoint 5: it checks the cache, takes the lock, then checks again, and both checks are counted. A warm read counts once.

So the textbook formula `hits / (hits + misses)` understates your real ratio. In my test, 7 requests (5 hits, 2 cold loads) gave `5 / (5 + 4) = 56%`, but the true ratio was `5 / 7 = 71%`. For this configuration, use:

```
hit ratio = hits / (hits + misses / 2)
```

For the interview, don't just quote the formula. Say that you noticed the counter double-counted under the locking writer and corrected for it. It shows you checked the number rather than trusted it.

## What to watch in production

1. **Hit ratio.** On a read-heavy workload, below roughly 80% means something is off: the TTL is too short, the keys are too varied, or you're caching the wrong thing.
2. **Evictions.** `docker compose exec redis redis-cli info stats | grep evicted_keys`. A rising number means Redis is too small for your working set.
3. **Memory.** `redis-cli info memory | grep used_memory_human`.
4. **Latency of the cached endpoint compared with the uncached one**, and the database load before and after.

## What I skipped on purpose

An `X-Cache: HIT` or `MISS` response header, which the original plan mentioned as optional. Spring's cache layer is transparent: the controller never learns whether a call was served from the cache. Adding the header means a filter or a manual `Cache` lookup, and it would change code we already verified. The log line and the counters answer the same question.

## Verify

| Test                                                                | Expected                                                                  |
| :------------------------------------------------------------------ | :------------------------------------------------------------------------ |
| `redis-cli config get maxmemory-policy`                             | `allkeys-lru`                                                             |
| `redis-cli config get maxmemory`                                    | `67108864`                                                                |
| `curl localhost:8080/actuator/metrics`                              | Lists `cache.gets`, `cache.puts`, `cache.removals`, `cache.lock.duration` |
| 1 cold GET, then 4 warm GETs of the same id, then read `cache.gets` | About 4 hits and 2 misses added (the cold read counts twice)              |
| PUT a product, then read `cache.puts`                               | Count goes up                                                             |
| DELETE a product, then read `cache.removals`                        | Count goes up                                                             |
| Compute `hits / (hits + misses/2)` after about 20 mixed reads       | A sensible ratio, close to the real share of reads served from Redis      |

## Likely problems

| Symptom                                                           | Cause                                                                                                                                                   |
| :---------------------------------------------------------------- | :------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `/actuator/metrics` returns 404                                   | The `management.endpoints.web.exposure.include` line is missing, or you didn't restart                                                                  |
| No `cache.*` metrics in the list                                  | `.enableStatistics()` is missing, or no cache call has happened yet                                                                                     |
| `cache.gets` has no `result` tag                                  | You called it without a tag. Add `?tag=result:hit`                                                                                                      |
| Metrics reset to 0 after a restart                                | Expected. They live in the app's memory, and a real system exports them to a monitoring tool                                                            |
| Redis keeps the old policy after editing the file                 | You edited the compose file but didn't run `docker compose up -d`. A plain restart won't pick up a new command                                          |
| `docker compose up -d` fails with a Postgres authentication error | Your compose file and `application.properties` use different credentials. That has nothing to do with this checkpoint, so check them against each other |