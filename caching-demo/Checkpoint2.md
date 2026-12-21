# Checkpoint 2: The slow baseline

**Recap:** Checkpoint 1 gave you Postgres, Redis, a `Product` entity, a repository and five seeded rows. The app starts and connects to both.

**This checkpoint:** one read endpoint, `GET /api/products/{id}`, with no cache and a deliberate 300 ms delay. We write down the baseline numbers now, so Checkpoint 3 has something to beat. I haven't changed any of your files.

## What we'll build

```
Request → ProductController → ProductService → ProductRepository → Postgres
                                   ↑
                          Thread.sleep(300) lives here
```

You'll create five files, in this order, because each one depends on the one before:

| #   | File                       | Package      |
| :-- | :------------------------- | :----------- |
| 1   | `ProductResponse`          | `dto`        |
| 2   | `ProductNotFoundException` | `exception`  |
| 3   | `ProductService`           | `service`    |
| 4   | `ProductController`        | `controller` |
| 5   | `GlobalExceptionHandler`   | `exception`  |

Create the new packages: `dto`, `exception`, `service`, `controller`. They sit next to `model`, `repository` and `config` under `com.sunbreathingcode.caching_demo`.

## Step 1: The response DTO

A DTO (data transfer object) is the shape of data you send over the wire. It's the iOS `Codable` struct you'd send to the client, as opposed to your Core Data object.

`dto/ProductResponse.java`:

```java
package com.sunbreathingcode.caching_demo.dto;

import com.sunbreathingcode.caching_demo.model.Product;

import java.math.BigDecimal;
import java.time.Instant;

public record ProductResponse(
        Long id,
        String name,
        BigDecimal price,
        String description,
        Instant updatedAt
) {
    public static ProductResponse from(Product product) {
        return new ProductResponse(
                product.getId(),
                product.getName(),
                product.getPrice(),
                product.getDescription(),
                product.getUpdatedAt()
        );
    }
}
```

Why:

1. **A `record` is an immutable data class.** It's like a Swift `struct` with `let` properties. Java generates the constructor, getters, `equals` and `toString` for you. Its accessors are `id()` rather than `getId()`.
2. **Why not return the `Product` entity directly?** The entity is tied to Hibernate. It can carry proxy objects and lazy-loaded fields, and returning it would let the table's shape leak into your API. In Checkpoint 3 we store this DTO in Redis, and a plain record serialises to JSON cleanly. Entities don't.
3. **`from(...)` is a static factory** that converts entity to DTO in one place. If you add a column later, you edit one method.

## Step 2: The "not found" exception

`exception/ProductNotFoundException.java`:

```java
package com.sunbreathingcode.caching_demo.exception;

public class ProductNotFoundException extends RuntimeException {

    public ProductNotFoundException(Long id) {
        super("Product " + id + " not found");
    }
}
```

1. **`RuntimeException` is an unchecked exception.** Java also has *checked* exceptions that you must declare or catch. Spring code uses unchecked ones, so exceptions can pass up through the layers to one central handler.
2. **The service throws a domain exception**, not an HTTP status. The service layer shouldn't know about HTTP. The handler in Step 5 converts it to a 404.

## Step 3: The service, with the deliberate slowness

`service/ProductService.java`:

```java
package com.sunbreathingcode.caching_demo.service;

import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import com.sunbreathingcode.caching_demo.exception.ProductNotFoundException;
import com.sunbreathingcode.caching_demo.repository.ProductRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ProductService {

    private static final Logger log = LoggerFactory.getLogger(ProductService.class);

    private final ProductRepository productRepository;

    public ProductService(ProductRepository productRepository) {
        this.productRepository = productRepository;
    }

    public ProductResponse getById(Long id) {
        long start = System.nanoTime();

        ProductResponse response = productRepository.findById(id)
                .map(ProductResponse::from)
                .orElseThrow(() -> new ProductNotFoundException(id));

        simulateSlowQuery();

        long tookMs = (System.nanoTime() - start) / 1_000_000;
        log.info("DB read for product {} took {} ms", id, tookMs);
        return response;
    }

    // Simulates an expensive query or a slow downstream call.
    private void simulateSlowQuery() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while simulating slow query", e);
        }
    }
}
```

Why:

1. **`@Service`** is the same idea as `@Component` from the seeder: Spring creates one instance and injects dependencies through the constructor. The name documents which layer it is.
2. **`findById` returns an `Optional<Product>`**, like a Swift optional. `.map(...)` converts the entity if present. `.orElseThrow(...)` throws if it's empty. This replaces a null check.
3. **`ProductResponse::from` is a method reference**, shorthand for `p -> ProductResponse.from(p)`.
4. **The log line is the most important part.** In Checkpoint 3 we put `@Cacheable` on `getById`. On a cache hit, Spring skips the method, so **this log line won't print**. A missing log line is how you'll prove the cache is working, along with the lack of SQL.
5. **Interrupt handling.** `Thread.sleep` forces you to handle `InterruptedException`. The correct habit is to restore the interrupt flag and rethrow. Don't swallow it with an empty `catch`.
6. **The slowness is separate from the DB call on purpose.** It stands in for what real systems do: joins across tables, aggregations, a call to another service or a rate-limited third-party API.

## Step 4: The controller

`controller/ProductController.java`:

```java
package com.sunbreathingcode.caching_demo.controller;

import com.sunbreathingcode.caching_demo.dto.ProductResponse;
import com.sunbreathingcode.caching_demo.service.ProductService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/products")
public class ProductController {

    private final ProductService productService;

    public ProductController(ProductService productService) {
        this.productService = productService;
    }

    @GetMapping("/{id}")
    public ProductResponse getById(@PathVariable Long id) {
        return productService.getById(id);
    }
}
```

Why:

1. **`@RestController`** means every method's return value is written to the HTTP response as JSON. Spring turns the record into JSON for you with Jackson.
2. **`@RequestMapping("/api/products")`** is the base path for the class, and `@GetMapping("/{id}")` adds the rest.
3. **`@PathVariable`** takes the `{id}` from the URL and converts it to a `Long`. A non-numeric id like `/api/products/abc` gives a 400 automatically.
4. **The controller does no work of its own.** It translates HTTP to a method call and back. Business logic stays in the service.

## Step 5: The 404 handler

`exception/GlobalExceptionHandler.java`:

```java
package com.sunbreathingcode.caching_demo.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ProductNotFoundException.class)
    public ProblemDetail handleNotFound(ProductNotFoundException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }
}
```

1. **`@RestControllerAdvice`** makes this class apply to every controller. It works like a global `catch` for the whole web layer.
2. **`@ExceptionHandler`** says "when a controller or service throws this type, run this method instead of returning a 500".
3. **`ProblemDetail`** is Spring's built-in implementation of RFC 9457, the standard JSON error format (`status`, `title`, `detail`). It's the same format you used in your other projects, so error responses look consistent.

## Step 6: Run and measure

Make sure the containers are up (`docker compose ps`), then:

```bash
./mvnw spring-boot:run
```

In a second terminal, use `curl` with its timing option so you see the total time per request:

```bash
curl -s -o /dev/null -w "status=%{http_code} time=%{time_total}s\n" localhost:8080/api/products/1
```

Run it three times. Then try a missing id and a bad id:

```bash
curl -i localhost:8080/api/products/999
curl -i localhost:8080/api/products/abc
```

Also look at the app log. Each successful read should print a SQL `select` and your `DB read for product 1 took ... ms` line.

## Verify

| Test                               | Expected                                                               |
| :--------------------------------- | :--------------------------------------------------------------------- |
| GET `/api/products/1`, three times | 200, about 0.30–0.35 s each. **Write your numbers down**               |
| Body of the response               | JSON with `id`, `name`, `price`, `description`, `updatedAt`            |
| App log per request                | One `select ... from product` and `DB read for product 1 took ~300 ms` |
| GET `/api/products/999`            | 404, JSON with `"status":404` and `"detail":"Product 999 not found"`   |
| GET `/api/products/abc`            | 400                                                                    |

Your baseline for Checkpoint 3 (fill in your own numbers):

| Request               | Time  | SQL in log? |
| :-------------------- | :---- | :---------- |
| 1st read of product 1 | ___ s | Yes         |
| 2nd read of product 1 | ___ s | Yes         |
| 3rd read of product 1 | ___ s | Yes         |

Every read costing the same is the problem we're about to fix.

## Design decisions to remember

1. **Measure before you optimise.** The first thing an interviewer wants to hear is evidence: "This endpoint's p95 is 300 ms and gets 500 requests per second, so caching is worth the complexity." If it were 2 ms, adding a cache would make the system worse.
2. **What makes data a good cache candidate?** Read far more often than written, expensive to produce, and fine to be a little stale. Product details fit. An account balance doesn't.
3. **Return a DTO from the service.** That sets up Checkpoint 3: the DTO is what we'll store in Redis, so the cache holds a stable, flat shape instead of a Hibernate object.
4. **Throw a domain exception, map it in one place.** When we cache "not found" results in Checkpoint 5, this exception is the signal we'll hook into.

## Likely problems

| Symptom                                               | Cause                                                                                                                                                                                                               |
| :---------------------------------------------------- | :------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 404 on `/api/products/1`                              | The seed didn't run. Check that `select count(*) from product` returns 5 in psql. Ids start at 1 on a fresh database, but if you restarted with a volume the ids can differ, so check with `select id from product` |
| `Whitelabel Error Page` or 404 on every route         | The controller package isn't under `com.sunbreathingcode.caching_demo`, so component scanning doesn't find it                                                                                                       |
| `No qualifying bean of type ProductService`           | `@Service` is missing, or the class is outside the scanned package                                                                                                                                                  |
| JSON fields missing or empty                          | A getter is missing in `Product`, so `ProductResponse.from` can't compile. Check the compiler first                                                                                                                 |
| First request slower than 300 ms (for example 800 ms) | JVM and Hibernate warm-up. Ignore the first call and use calls 2 and 3 for your baseline                                                                                                                            |