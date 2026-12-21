# Checkpoint 1: Setup, Postgres, Redis and the entity

**Recap:** nothing yet. This is the foundation. By the end, the app starts, connects to Postgres and Redis, and has a `product` table with seed rows.

## Step 1: Understand the layers you're about to create

Coming from iOS, this is the rough mapping:

| Layer      | Package      | iOS analogy                                           | Added in     |
| :--------- | :----------- | :---------------------------------------------------- | :----------- |
| Controller | `controller` | The view controller that receives a request           | Checkpoint 2 |
| Service    | `service`    | The view model or use-case class                      | Checkpoint 2 |
| Repository | `repository` | The data-access layer (like Core Data fetch requests) | Now          |
| Model      | `model`      | The persistent model (`NSManagedObject`)              | Now          |
| DTO        | `dto`        | The struct you send over the wire                     | Checkpoint 2 |
| Config     | `config`     | Setup code in `AppDelegate`                           | Now          |

Create these folders (packages) under `src/main/java/com/sunbreathingcode/caching_demo/`: `model`, `repository`, `config`. Create the others when you need them.

## Step 2: `docker-compose.yml`

Docker Compose runs Postgres and Redis for you. Think of it as a simulator for backend infrastructure. Put this in the empty `docker-compose.yml`:

```yaml
services:
  postgres:
    image: postgres:16
    environment:
      POSTGRES_DB: cachingdb
      POSTGRES_USER: caching
      POSTGRES_PASSWORD: caching
    ports:
      - "5433:5432"

  redis:
    image: redis:7
    ports:
      - "6379:6379"
```

- `5433:5432` means "your Mac's port 5433 forwards to port 5432 inside the container". I used 5433 so it doesn't clash with a Postgres you may have installed locally. It also matches your other projects.
- The data disappears when you remove the containers. That's fine here, because the seed runner recreates it. A cache demo doesn't need durable data.

Start it from the `caching-demo` folder:

```bash
docker compose up -d
docker compose ps
```

Both services should show as running.

## Step 3: `application.properties`

```properties
spring.application.name=caching-demo

# --- Postgres ---
spring.datasource.url=jdbc:postgresql://localhost:5433/cachingdb
spring.datasource.username=caching
spring.datasource.password=caching

# --- JPA / Hibernate ---
spring.jpa.hibernate.ddl-auto=update
spring.jpa.show-sql=true

# --- Redis ---
spring.data.redis.host=localhost
spring.data.redis.port=6379

# --- Cache ---
spring.cache.type=redis
```

What each group does:

1. **Datasource:** the JDBC URL is `jdbc:postgresql://host:port/database`. Spring Boot reads these keys and builds the connection pool for you, so you write no setup code.
2. **`ddl-auto=update`:** Hibernate (the ORM that implements JPA) looks at your `@Entity` classes and creates or alters tables at startup. It's quick for learning. In production you'd use migrations (Flyway) because auto-altering a live schema is risky.
3. **`show-sql=true`:** prints every SQL statement. This is what lets us *see* the cache working later: a cache hit prints no SQL.
4. **Redis keys:** Boot connects to Redis on startup, but doesn't fail if it's down. It connects lazily when first used.
5. **`spring.cache.type=redis`:** tells Spring's cache abstraction to use Redis. It does nothing until we add `@EnableCaching` in Checkpoint 3.

## Step 4: The `Product` entity

Create `model/Product.java`.

```java
package com.sunbreathingcode.caching_demo.model;

import jakarta.persistence.*;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "product")
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false, precision = 10, scale = 2)
    private BigDecimal price;

    @Column(length = 500)
    private String description;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private Instant updatedAt;

    protected Product() {
        // required by JPA
    }

    public Product(String name, BigDecimal price, String description) {
        this.name = name;
        this.price = price;
        this.description = description;
    }

    // getters for all fields; setters for name, price, description
}
```

Then add the getters and setters yourself. Your IDE can generate them (**Code → Generate → Getter and Setter** in IntelliJ). Lombok is on your classpath, but writing them by hand matches your preference and keeps the code visible. Getters go on all five fields. Setters go on `name`, `price` and `description` only. Don't add a setter for `id` or `updatedAt`, because the framework owns them.

Why it looks like this:

1. **`@Entity` and `@Table`:** this class maps to the `product` table, like a Core Data entity.
2. **`GenerationType.IDENTITY`:** Postgres generates the id (auto-increment). Simple and fine for this project.
3. **`BigDecimal` for price:** never use `double` for money, because `0.1 + 0.2 != 0.3` in floating point. `precision = 10, scale = 2` means up to 10 digits with 2 after the decimal point.
4. **`@UpdateTimestamp`:** Hibernate sets `updatedAt` on every update. We'll use it in Checkpoint 4 to show that the cache returns fresh data after a PUT.
5. **`Instant`:** a UTC point in time. It avoids time-zone bugs, the same reason you'd prefer `Date` over a locale-dependent string on iOS.
6. **The `protected` no-arg constructor:** JPA creates objects through reflection and needs it. The public constructor is the one *you* use. It leaves out `id` and `updatedAt` on purpose, since the system sets them.

## Step 5: The repository

Create `repository/ProductRepository.java`:

```java
package com.sunbreathingcode.caching_demo.repository;

import com.sunbreathingcode.caching_demo.model.Product;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProductRepository extends JpaRepository<Product, Long> {
}
```

It's an interface with no body. Spring Data JPA generates the implementation at startup, giving you `findById`, `save`, `findAll`, `deleteById`, `count` and more. `Product` is the entity type and `Long` is the id type.

## Step 6: The seed runner

Create `config/DataSeeder.java`:

```java
package com.sunbreathingcode.caching_demo.config;

import com.sunbreathingcode.caching_demo.model.Product;
import com.sunbreathingcode.caching_demo.repository.ProductRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

@Component
public class DataSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);

    private final ProductRepository productRepository;

    public DataSeeder(ProductRepository productRepository) {
        this.productRepository = productRepository;
    }

    @Override
    public void run(String... args) {
        if (productRepository.count() > 0) {
            return;
        }
        productRepository.saveAll(List.of(
                new Product("Mechanical Keyboard", new BigDecimal("129.99"), "Hot-swappable, 75% layout"),
                new Product("USB-C Hub", new BigDecimal("49.50"), "7 ports with HDMI"),
                new Product("Monitor Stand", new BigDecimal("39.00"), "Aluminium, adjustable height"),
                new Product("Webcam 1080p", new BigDecimal("59.90"), "Built-in microphone"),
                new Product("Desk Mat", new BigDecimal("24.00"), "900 x 400 mm, felt")
        ));
        log.info("Seeded {} products", productRepository.count());
    }
}
```

How it works:

1. **`@Component`:** tells Spring "create one instance of this class and manage it". Spring creates every `@Component` at startup. This is how dependency injection (DI) works, and it replaces you calling `init()` and passing objects around yourself.
2. **Constructor injection:** Spring sees the constructor needs a `ProductRepository`, finds the generated one, and passes it in. This is the explicit style you prefer. With a single constructor you don't need `@Autowired`.
3. **`CommandLineRunner`:** its `run` method executes once, right after the app finishes starting. It's similar to `application(_:didFinishLaunchingWithOptions:)`.
4. **The `count() > 0` guard:** restarting the app doesn't insert duplicates.
5. **`LoggerFactory`:** your logger. Prefer it to `System.out.println`, because it adds timestamps and levels, and we'll use the log heavily to spot cache misses.

## Step 7: Run it

```bash
./mvnw spring-boot:run
```

Look for these in the log:
- `HikariPool-1 - Start completed` (the Postgres connection pool is up)
- `create table product (...)` (Hibernate created the table)
- `Seeded 5 products`
- `Started CachingDemoApplication in ...`

## Verify

| Test                                                                                                  | Expected                                                                                                              |
| :---------------------------------------------------------------------------------------------------- | :-------------------------------------------------------------------------------------------------------------------- |
| `docker compose ps`                                                                                   | `postgres` and `redis` both `running`                                                                                 |
| `docker compose exec redis redis-cli ping`                                                            | `PONG`                                                                                                                |
| `docker compose exec postgres psql -U caching -d cachingdb -c "select id, name, price from product;"` | 5 rows                                                                                                                |
| `docker compose exec postgres psql -U caching -d cachingdb -c "\d product"`                           | Columns `id`, `name`, `price`, `description`, `updated_at`                                                            |
| Restart the app                                                                                       | No new seed message, still 5 rows                                                                                     |
| `curl localhost:8080/actuator/health`                                                                 | Probably a 404. Actuator only exposes `health` once the web layer is up, and we expose more endpoints in Checkpoint 6 |

## Likely problems

| Symptom                                                                     | Cause                                                                                                                                                           |
| :-------------------------------------------------------------------------- | :-------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `Cannot connect to the Docker daemon`                                       | Docker Desktop isn't running                                                                                                                                    |
| `Connection to localhost:5433 refused`                                      | The containers aren't up yet, or the port in the URL doesn't match the compose file                                                                             |
| `Port 5433 / 6379 already allocated`                                        | Something local already uses it. Change the left-hand number in the compose file and in the properties                                                          |
| `password authentication failed`                                            | The `POSTGRES_*` values and the datasource properties don't match. If you changed them after first start, run `docker compose down -v` to delete the old volume |
| `CachingDemoApplicationTests.contextLoads` fails when you run `./mvnw test` | Expected if the containers are stopped. That test starts the whole app, so it needs Postgres. Keep the containers running                                       |

## What you learned

- How Spring Boot wires infrastructure from `application.properties` alone.
- Entity, repository and component, and how DI gives the seeder its repository.
- Why we log SQL: it will show us exactly when a request touched the database.

When Verify passes, tell me and I'll walk through Checkpoint 2, the slow baseline. If anything above fails, paste the log and I'll look at it.