# Checkpoint 4: Invalidation on update and delete

**Recap:** Checkpoint 3 made reads fast. The first read of a product goes to Postgres, and the next ones come from Redis under keys like `v1:products::1` with a 10-minute TTL.

**The problem now:** the cache has no idea when the database changes. This checkpoint adds create, update and delete, shows you the bug that caching causes, and then fixes it. I haven't changed any of your files.

You'll touch these files:

| #   | File                                | Change                                           |
| :-- | :---------------------------------- | :----------------------------------------------- |
| 1   | `dto/ProductRequest.java`           | New: body for create and update, with validation |
| 2   | `service/ProductService.java`       | Add `create`, `update`, `delete`                 |
| 3   | `controller/ProductController.java` | Add `POST`, `PUT`, `DELETE`                      |

## Step 1: The request DTO

`dto/ProductRequest.java`:

```java
package com.sunbreathingcode.caching_demo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record ProductRequest(
        @NotBlank String name,
        @NotNull @Positive BigDecimal price,
        @Size(max = 500) String description
) {
}
```

1. **Input and output are separate types.** `ProductRequest` is what a client may send. `ProductResponse` is what you return. A client must never be able to set `id` or `updatedAt`, so those fields don't exist on the request.
2. **One record for both create and update.** The fields are identical, so a second class would be duplication. If update later allows partial changes, split them.
3. **The annotations are rules.** They're enforced when the controller parameter has `@Valid` (Step 3). A violation gives an automatic 400 before your code runs. `@NotBlank` also rejects `""` and `"   "`, which `@NotNull` wouldn't.

## Step 2: First, write the bug on purpose

Add these three methods to `ProductService`, **without any cache annotation yet**. We want to see the problem first.

```java
public ProductResponse create(ProductRequest request) {
    Product saved = productRepository.save(
            new Product(request.name(), request.price(), request.description()));
    return ProductResponse.from(saved);
}

public ProductResponse update(Long id, ProductRequest request) {
    Product product = productRepository.findById(id)
            .orElseThrow(() -> new ProductNotFoundException(id));
    product.setName(request.name());
    product.setPrice(request.price());
    product.setDescription(request.description());
    return ProductResponse.from(productRepository.saveAndFlush(product));
}

public void delete(Long id) {
    if (!productRepository.existsById(id)) {
        throw new ProductNotFoundException(id);
    }
    productRepository.deleteById(id);
}
```

You'll need imports for `ProductRequest` and `Product`.

Notes on the code:

1. **`update` reads through the repository, not through `getById`.** `getById` is the cached read, and it returns a DTO. Updating from a cached copy could write stale data back to the database. Writes always start from the source of truth. Calling `getById` from inside the same class would also skip the cache proxy, as we discussed in Checkpoint 3.
2. **`saveAndFlush`, not `save`.** `@UpdateTimestamp` fills `updatedAt` when Hibernate flushes to the database. A plain `save` may flush later, so the DTO you build would carry the *old* timestamp. `saveAndFlush` forces the flush first.
3. **No `@Transactional` on purpose.** Each repository call is its own transaction, so the database commit finishes *before* the method returns. That matters in the next step, because Spring updates the cache after the method returns. If the whole method were one transaction, the cache could be updated before the commit (see decision 2 below).
4. **`delete` checks existence first** so a missing id gives 404 rather than a silent success. (`deleteById` on a missing id does nothing in current Spring Data.)

## Step 3: The controller endpoints

Add to `ProductController`:

```java
@PostMapping
public ResponseEntity<ProductResponse> create(@Valid @RequestBody ProductRequest request) {
    ProductResponse created = productService.create(request);
    return ResponseEntity
            .created(URI.create("/api/products/" + created.id()))
            .body(created);
}

@PutMapping("/{id}")
public ProductResponse update(@PathVariable Long id,
                              @Valid @RequestBody ProductRequest request) {
    return productService.update(id, request);
}

@DeleteMapping("/{id}")
@ResponseStatus(HttpStatus.NO_CONTENT)
public void delete(@PathVariable Long id) {
    productService.delete(id);
}
```

Imports: `jakarta.validation.Valid`, `java.net.URI`, `org.springframework.http.HttpStatus`, `org.springframework.http.ResponseEntity`, and the `PostMapping`, `PutMapping`, `DeleteMapping`, `RequestBody` and `ResponseStatus` annotations.

1. **`@RequestBody`** turns the JSON body into a `ProductRequest`. **`@Valid`** runs the rules from Step 1.
2. **201 with a `Location` header** is the REST convention for "created, and here is where to find it". It needs `ResponseEntity` so you control the status and headers.
3. **`204 No Content`** for delete: success with nothing to return.

## Step 3b: See the bug

Restart and run this sequence:

```bash
# 1. Read product 1 (fills the cache)
curl -s localhost:8080/api/products/1

# 2. Change the price
curl -s -X PUT localhost:8080/api/products/1 \
  -H "Content-Type: application/json" \
  -d '{"name":"Mechanical Keyboard","price":1.00,"description":"Hot-swappable, 75% layout"}'

# 3. Read again
curl -s localhost:8080/api/products/1

# 4. Ask the database directly
docker compose exec postgres psql -U caching -d cachingdb -c "select id, price from product where id = 1;"
```

You'll see: the PUT response says `1.00`, the database says `1.00`, but step 3 still shows the **old price** (`129.99`). That's what a cache does to your data when nothing tells it the source changed. Every user is now served wrong data until the 10-minute TTL expires. This is the real cost of caching.

Check Redis too: `redis-cli get "v1:products::1"` still holds the old JSON.

## Step 4: Fix it with `@CachePut` and `@CacheEvict`

Put one annotation on `update` and one on `delete`:

```java
@CachePut(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id")
public ProductResponse update(Long id, ProductRequest request) { ... }

@CacheEvict(cacheNames = CacheConfig.PRODUCTS_CACHE, key = "#id")
public void delete(Long id) { ... }
```

Imports: `org.springframework.cache.annotation.CachePut` and `CacheEvict`.

How each one behaves:

| Annotation    | What it does                                                           | When it runs                          |
| :------------ | :--------------------------------------------------------------------- | :------------------------------------ |
| `@CachePut`   | Always runs the method, then stores the **return value** under the key | After the method returns successfully |
| `@CacheEvict` | Deletes the key                                                        | After the method returns successfully |
| `@Cacheable`  | Skips the method if the key exists                                     | Before the method                     |

1. **Why `@CachePut` on update:** the method already has the freshest data (the DTO it just built from the saved row), so storing it saves the next reader a 300 ms miss. The return type `ProductResponse` is the same type `getById` caches, which is required. If they differed, readers would get the wrong shape from the cache.
2. **Why `@CacheEvict` on delete:** there's no value to store. The next read misses, goes to the database, finds nothing and returns 404.
3. **Failure means no cache change.** If the method throws (a 404 on an unknown id, or a database error), neither annotation runs. A failed write therefore never changes the cache.
4. **`create` has no annotation.** A new product can't already be in the cache. The first read fills it. You could `@CachePut` with `key = "#result.id"`, but you'd be caching something nobody has asked for yet. Most caches should be filled by demand.

Restart, run the bug sequence again, and the third call now returns `1.00`.

## Design decisions to remember

1. **Evict versus update the cache on a write.** Evict is the safer default. The next read rebuilds from the database, the source of truth, so the cache can't hold something the database wouldn't return. Put saves one database trip but risks a cached value that differs from what a read would produce. We use put for update because its output is exactly the read shape, and evict where there is nothing to store. Say that you'd *default* to evict when unsure.
2. **The commit-versus-cache race.** There are two orderings that could go wrong:
   - **Cache updated before the DB commits.** Another request reads, misses, loads the old row from the DB, and caches it, overwriting your fresh put. Then the commit lands. The cache is now stale until the TTL. Avoiding `@Transactional` here keeps the commit before the cache update.
   - **A slow reader overwrites a fresh value.** A reader misses, reads the old row, gets paused, a writer updates and puts, then the reader finally stores its old data. This race is harder to remove.

   In both cases the TTL is the backstop, which is why every entry has one. The strict fix is to evict after commit with `@TransactionalEventListener(phase = AFTER_COMMIT)`, plus versioning for the second case. Name it in the interview, you don't need to build it.
3. **List endpoints are the hard part of invalidation.** If you cached `GET /api/products` as one entry, any create, update or delete makes it wrong, so every write path would need `@CacheEvict(allEntries = true)` on the list cache. It also needs a typed serializer for `List<ProductResponse>`, which `JacksonJsonRedisSerializer` supports through a `JavaType`. We skip it here. The lesson: *cache only what you can reliably invalidate*, and that a list is invalidated by any change to any member.
4. **Two ways to invalidate, use both.** Explicit eviction keeps data fresh. The TTL cleans up after your mistakes. Eviction alone depends on every code path remembering to evict. TTL alone is stale for up to its whole length.
5. **Writers that bypass your code.** Run this to see it:

   ```bash
   docker compose exec postgres psql -U caching -d cachingdb \
     -c "update product set price = 5.00 where id = 2;"
   ```

   Read product 2 through the API before and after. The cache doesn't know, so it serves the old price. A DBA script, another service or a bulk import does exactly this. The real fixes are an event (for example `product.updated` on Kafka), change data capture, or a short TTL. Say this out loud.
6. **Why `delete` throws 404 first.** A delete that silently succeeds on a missing id would still run `@CacheEvict` and look fine. Throwing on missing keeps behaviour consistent with `GET`.

## Verify

| Test                                                     | Expected                                                                                    |
| :------------------------------------------------------- | :------------------------------------------------------------------------------------------ |
| Without the annotations: GET, PUT a new price, GET       | Old price returned (the bug), Redis still holds the old JSON                                |
| With `@CachePut`: GET, PUT price `1.00`, GET             | `1.00`, and **no SQL and no slow-read log** on the last GET (served from the updated cache) |
| `redis-cli get "v1:products::1"` after the PUT           | JSON contains the new price and a new `updatedAt`                                           |
| POST a new product with valid JSON                       | 201, `Location: /api/products/6`, body with id                                              |
| GET the new id twice                                     | Slow once, then fast                                                                        |
| POST with `"name":""` or `"price":-5`                    | 400                                                                                         |
| PUT `/api/products/999`                                  | 404, and no key `v1:products::999` in Redis                                                 |
| DELETE `/api/products/1`, then `redis-cli keys '*'`      | 204, and `v1:products::1` is gone                                                           |
| GET `/api/products/1` after the delete                   | 404                                                                                         |
| DELETE `/api/products/1` again                           | 404                                                                                         |
| `psql` update of product 2, then read it through the API | Still the old price (writers that bypass the app)                                           |

## Likely problems

| Symptom                                           | Cause                                                                                                                                                                        |
| :------------------------------------------------ | :--------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| The PUT works but GET still shows the old price   | The annotation is on the wrong method, or `@CachePut`'s `key` doesn't match the `@Cacheable` key. Both must resolve to `1` for id 1, and both must use the same `cacheNames` |
| `updatedAt` in the PUT response is the old time   | You used `save` instead of `saveAndFlush`                                                                                                                                    |
| 400 on a valid POST                               | Missing `Content-Type: application/json` header                                                                                                                              |
| Validation annotations ignored                    | `@Valid` is missing on the controller parameter                                                                                                                              |
| `NoSuchMethodError` or similar on `@Valid` import | You imported `javax.validation.Valid` instead of `jakarta.validation.Valid`                                                                                                  |
| Deleted product still returned                    | `@CacheEvict` is missing, or on a method in a class where calls skip the proxy                                                                                               |