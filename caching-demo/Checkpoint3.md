# Checkpoint 3: Cache-aside with Redis and a TTL

**Recap:** Checkpoint 2 gave you `GET /api/products/{id}`, which takes about 300 ms on every call and logs `DB read for product N took ...ms`. This checkpoint makes the second and later reads fast.

## The idea in one picture

```
GET /api/products/1
        │
        ▼
 ProductController ──► [Spring cache proxy] ──► Redis: key "v1:products::1"?
                              │                         │
                              │                  HIT ───┘ return JSON, skip the method
                              │
                         MISS ▼
                       ProductService.getById  (300 ms, SQL)
                              │
                              ▼
                       store result in Redis with TTL, return it
```

This is the cache-aside pattern, and your service code stays unchanged apart from one annotation.

You'll touch two places:

| #   | File                          | Change                                                            |
| :-- | :---------------------------- | :---------------------------------------------------------------- |
| 1   | `config/CacheConfig.java`     | New: enables caching and configures Redis (TTL, key prefix, JSON) |
| 2   | `service/ProductService.java` | Add `@Cacheable` to `getById`                                     |

## Step 1: `CacheConfig`

`config/CacheConfig.java`:

```java
package com.sunbreathingcode.caching_demo.config;

import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;

import java.time.Duration;

@Configuration
@EnableCaching
public class CacheConfig {

    public static final String PRODUCTS_CACHE = "products";

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory) {

        RedisCacheConfiguration defaults = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(10))
                .prefixCacheNameWith("v1:");

        RedisCacheConfiguration productsConfig = defaults.serializeValuesWith(
                SerializationPair.fromSerializer(
                        new JacksonJsonRedisSerializer<>(ProductResponse.class)));

        return RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(defaults)
                .withCacheConfiguration(PRODUCTS_CACHE, productsConfig)
                .build();
    }
}
```

Piece by piece:

1. **`@Configuration`** marks a class that defines beans. It's like a setup file that tells Spring how to build objects it can't create on its own.
2. **`@EnableCaching`** is the switch. Without it, `@Cacheable` annotations are silently ignored and nothing is cached. Forgetting this line is a common mistake.
3. **`@Bean` method:** whatever it returns becomes a managed object. `RedisConnectionFactory` is a parameter, so Spring passes in the Redis connection that Boot built from your `application.properties` (explicit injection, like your constructors).
4. **`entryTtl(10 minutes)`:** every cached entry is deleted by Redis itself after 10 minutes. This is your safety net for wrong or forgotten invalidation (Checkpoint 4).
5. **`prefixCacheNameWith("v1:")`:** the final Redis key becomes `v1:products::1`. The `v1` is a format version. If you ever change the shape of `ProductResponse`, bump it to `v2` and old entries are simply never read again, instead of failing to deserialize.
6. **`JacksonJsonRedisSerializer<>(ProductResponse.class)`:** stores the value as plain JSON and reads it back as a `ProductResponse`. Java's default serializer would store unreadable binary. JSON can be read in `redis-cli`, and it survives refactors better.
7. **Why a typed serializer, not a "generic" one?** The generic serializer writes the Java class name into the JSON so it can read any type back. That's flexible but fragile: records are final classes, and class names in stored data are a security and refactoring hazard. Since each cache holds one known type, naming the type is simpler and safer.
8. **`cacheDefaults` vs `withCacheConfiguration`:** defaults apply to any cache name without its own configuration. The `products` cache gets its own with the typed serializer.

## Step 2: Add `@Cacheable`

In `ProductService`, add the annotation on `getById` and its import:

```java
import com.sunbreathingcode.caching_demo.config.CacheConfig;
import org.springframework.cache.annotation.Cacheable;

@Cacheable(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id")
public ProductResponse getById(Long id) {
    // body unchanged
}
```

1. **`cacheNames`** picks the cache (`products`). We use the constant so a typo can't create a second, empty cache silently.
2. **`key = "#id"`** is a SpEL expression (Spring Expression Language). `#id` means "the method parameter called `id`". So `getById(1L)` is stored under `v1:products::1`.
3. **If `#id` fails to resolve** (an error about null keys or a missing parameter name), the cause is a compiler setting. Spring Boot's Maven parent normally compiles with `-parameters`, so it should work. As a fallback use `key = "#p0"` (first parameter).
4. **What Spring actually does.** At startup Spring wraps `ProductService` in a proxy. When the controller calls `getById`, it actually calls the proxy, which checks Redis first. On a hit your method never runs. On a miss your method runs and the proxy stores the return value.
5. **Only successful returns are cached.** When `getById` throws `ProductNotFoundException`, nothing is stored. Missing ids are therefore not cached yet. That's the "penetration" trap in Checkpoint 5.

## Step 3: Run and observe

Restart the app (the config changed), then:

```bash
for i in 1 2 3; do curl -s -o /dev/null -w "status=%{http_code} time=%{time_total}s\n" localhost:8080/api/products/1; done
```

Now look inside Redis:

```bash
docker compose exec redis redis-cli keys '*'
docker compose exec redis redis-cli get "v1:products::1"
docker compose exec redis redis-cli ttl "v1:products::1"
```

Run `ttl` twice a few seconds apart and watch it count down from 600.

(`keys *` is fine on a demo database. Never run it on a real Redis, because it blocks the server. Production code uses `SCAN`. Mention this in the interview.)

## Verify

| Test                             | Expected                                                                            |
| :------------------------------- | :---------------------------------------------------------------------------------- |
| 1st GET `/api/products/1`        | About 0.30 s, `select` in the log, `DB read ... took ~300 ms` line (**miss**)       |
| 2nd and 3rd GET                  | A few ms, **no SQL, no `DB read` log line** (**hits**)                              |
| `redis-cli keys '*'`             | `v1:products::1`                                                                    |
| `redis-cli get "v1:products::1"` | Readable JSON with `id`, `name`, `price`, `description`, `updatedAt`                |
| `redis-cli ttl "v1:products::1"` | A number at or below 600, counting down                                             |
| GET `/api/products/2`            | Slow once, then fast. Separate key per id                                           |
| GET `/api/products/999` twice    | 404 both times, **both slow**, nothing stored (this is the gap Checkpoint 5 closes) |

Fill in your before and after:

| Request  | Checkpoint 2 | Checkpoint 3 |
| :------- | :----------- | :----------- |
| 1st read | ___ s        | ___ s (miss) |
| 2nd read | ___ s        | ___ s (hit)  |
| 3rd read | ___ s        | ___ s (hit)  |

## See the TTL work (optional, 2 minutes)

Temporarily change `Duration.ofMinutes(10)` to `Duration.ofSeconds(20)` and restart. Read a product, wait 21 seconds, and read it again. It will be slow again and the log line comes back, because Redis deleted the entry on its own. Set it back to 10 minutes after.

## Design decisions to remember

1. **Cache-aside versus write-through versus write-behind.** We use cache-aside. The app owns the logic, the cache is optional, and a Redis failure doesn't corrupt writes. The price is a slow first read and possible stale data until the TTL or an eviction.

   | Pattern | Writes | Risk |
   |:--|:--|:--|
   | Cache-aside (ours) | DB only; cache filled on read | Stale until evicted or expired |
   | Write-through | Cache and DB together | Slower writes, caches things nobody reads |
   | Write-behind | Cache first, DB later | Data loss if the cache dies first |

2. **TTL on every entry.** Choose it from a business sentence: "a product price may be at most 10 minutes out of date." A cache without a TTL is a bug waiting for the first missed invalidation.
3. **Cache a DTO, not an entity.** It's flat, serializes cleanly, and can't drag a Hibernate session into Redis.
4. **Versioned prefix.** `v1:` is a cheap way to invalidate the whole cache after a format change.
5. **Same-class call gotcha (the number-one "my cache doesn't work" cause).** `@Cacheable` works through the proxy, so it only applies when the call comes *from another bean* such as the controller. If one method in `ProductService` calls `this.getById(...)`, it bypasses the proxy and the cache. `@Transactional` has the same limit.
6. **Cache is an optimisation, not a dependency.** Right now if Redis is down, `getById` throws a 500. We fix that in Checkpoint 5 with a `CacheErrorHandler`.

## Likely problems

| Symptom                                                           | Cause                                                                                                                                                                                      |
| :---------------------------------------------------------------- | :----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Every request is still slow, no key in Redis                      | `@EnableCaching` is missing, or `getById` is called from inside the same class                                                                                                             |
| `Unable to connect to Redis` / `RedisConnectionFailureException`  | Redis container isn't running, or the port in `application.properties` is wrong                                                                                                            |
| Key exists but the app logs a deserialization error               | An old entry written with a different serializer. Run `docker compose exec redis redis-cli flushall` and try again                                                                         |
| `IllegalArgumentException: Null key returned for cache operation` | `#id` didn't resolve. Use `key = "#p0"`                                                                                                                                                    |
| Compile error on `JacksonJsonRedisSerializer`                     | The import is wrong. It's `org.springframework.data.redis.serializer.JacksonJsonRedisSerializer`. Also check that you're not importing `tools.jackson` classes yourself, you don't need to |
| Only 1 key in Redis after reading 3 products                      | Fine only if you read one id. One key per id is expected                                                                                                                                   |