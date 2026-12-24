# Checkpoint 1: Project setup

**What we build and why:** a local Postgres and Redis in Docker, plus a versioned SQL migration that creates the `trip` table. The Spring Boot app must start and check that the table matches the Java entity.

## Recap
- Map approved, and Postgres port 5434 confirmed in CLAUDE.md.
- Your project is a bare Spring Initializr skeleton (Boot 4.2.1) with JPA and Web. Nothing runs yet.
- Your base package is `com.sunbreathingcode.ride_hailing_service`, with an underscore from Initializr. I use it as is.

## What we'll do
1. Write `compose.yaml` for Postgres 16 (port 5434) and Redis 7.
2. Add three dependencies to `pom.xml` and the database settings to `application.properties`.
3. Write the Flyway migration `V1__create_trip.sql`.
4. Write `TripStatus`, `Trip` and a `Clock` bean.
5. Start the app and verify.

## Design decisions

Some terms first:
- **Container:** a small isolated Linux process running one program, here Postgres. Docker starts it from an **image**, which is a packaged program.
- **Migration:** a SQL file that changes the schema. Flyway runs each file once, in version order.
- **Entity:** a Java class that maps to a database table (JPA). **JPA** is the Java standard for this, and **Hibernate** is the library that implements it.
- **Bean:** an object that Spring creates and hands to whoever needs it.

| Decision              | Alternative                                         | Why this one                                                                                                                                                                                 | Trade-off                                       |
| --------------------- | --------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------- |
| Flyway SQL migrations | `ddl-auto=update` (Hibernate changes tables itself) | Schema changes are reviewed, versioned and repeatable on every environment. `update` can't drop or rename safely, and nobody can see what it did.                                            | You write SQL by hand.                          |
| `ddl-auto=validate`   | `none`                                              | Hibernate checks at startup that the entity matches the table and refuses to start if not. A mismatch fails at startup, not at 2 a.m.                                                        | Slightly slower startup.                        |
| `open-in-view=false`  | Spring's default (`true`)                           | The default keeps a DB connection open for the whole HTTP request, even while rendering JSON. With `false`, lazy loading outside a service transaction fails loudly, which is what you want. | You must load what you need inside the service. |
| Inject a `Clock`      | Call `Instant.now()`                                | Tests can pass a fixed clock. We need this for the 30-second stale rule in checkpoint 3.                                                                                                     | One extra constructor parameter.                |
| Plain `compose.yaml`  | Spring Boot's Docker Compose support                | It needs another dependency, and you should see the plain tool first.                                                                                                                        | You run `docker compose up` yourself.           |

**Boot 4 vs Boot 3:** In Boot 4, Flyway needs its own `spring-boot-starter-flyway`. In Boot 3, adding `flyway-core` was enough. Interviewers still mostly see Boot 3, so know both.

**Dependencies:** `flyway`, `postgresql` and `flyway-database-postgresql` were all in the approved map's checkpoint 1 line. I'm not adding anything else. Lombok is already in your pom, and I won't use it here (you prefer hand-written code).

## Predict first
**Answer these three before you run anything:**
1. After the first successful start, which tables will exist in the database?
2. What happens if you start the app while the containers are stopped?
3. Imagine the entity has a field with no column in the table. What happens at startup?

## Steps

### Step 1: `compose.yaml` (project root)

A tiny standalone example first (not project code). `ports` maps `host:container`. A `volume` keeps data after the container is removed:

```yaml
services:
  web:
    image: nginx:alpine
    ports:
      - "8081:80"          # open localhost:8081 -> port 80 inside the container
    volumes:
      - webdata:/data      # named volume, survives `docker compose down`
volumes:
  webdata:
```

Now the project version:

```yaml
services:
  postgres:
    image: postgres:16
    container_name: ride-postgres
    environment:
      POSTGRES_DB: ridehailing
      POSTGRES_USER: ridehailing
      POSTGRES_PASSWORD: ridehailing   # dev only
    ports:
      - "5434:5432"                    # 5434 on your Mac -> 5432 inside the container
    volumes:
      - pgdata:/var/lib/postgresql/data

  redis:
    image: redis:7
    container_name: ride-redis
    ports:
      - "6379:6379"

volumes:
  pgdata:
```

### Step 2: `pom.xml` and `application.properties`

Add these inside `<dependencies>`:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-flyway</artifactId>
</dependency>
<dependency>
    <groupId>org.flywaydb</groupId>
    <artifactId>flyway-database-postgresql</artifactId> <!-- Flyway 10+ ships Postgres support as a separate module -->
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId> <!-- the JDBC driver -->
    <scope>runtime</scope>
</dependency>
```

`src/main/resources/application.properties`:

```properties
spring.application.name=ride-hailing-service

spring.datasource.url=jdbc:postgresql://localhost:5434/ridehailing
spring.datasource.username=ridehailing
spring.datasource.password=ridehailing

# Hibernate only checks the schema. Flyway owns it.
spring.jpa.hibernate.ddl-auto=validate
spring.jpa.open-in-view=false
```

### Step 3: `src/main/resources/db/migration/V1__create_trip.sql`

Mini example: Flyway looks for `V<version>__<description>.sql` (two underscores) in `db/migration`. It runs each file once and stores a **checksum** (a fingerprint of the file) in `flyway_schema_history`:

```sql
-- V1__create_note.sql
CREATE TABLE note (
    id   BIGINT PRIMARY KEY,
    text VARCHAR(200) NOT NULL
);
```

The project version:

```sql
CREATE TABLE trip (
    id           UUID             PRIMARY KEY,
    rider_id     VARCHAR(64)      NOT NULL,
    driver_id    VARCHAR(64),                       -- NULL until a driver is matched
    status       VARCHAR(20)      NOT NULL,
    pickup_lat   DOUBLE PRECISION NOT NULL,
    pickup_lng   DOUBLE PRECISION NOT NULL,
    requested_at TIMESTAMPTZ      NOT NULL,
    updated_at   TIMESTAMPTZ      NOT NULL,
    version      BIGINT           NOT NULL,         -- used by @Version (optimistic locking)
    CONSTRAINT trip_status_check CHECK (status IN
        ('REQUESTED','MATCHED','DRIVER_ARRIVED','IN_PROGRESS','COMPLETED','CANCELLED'))
);
```

`CHECK` makes the database reject a bad status even if our code has a bug.

### Step 4: Java classes

**Mini example for `@Entity` and `@Version`** (not project code). **Optimistic locking** means no one holds a lock. Each row has a counter, and an update says "change this row only if its counter is still N". If someone else got there first, the update fails. We use it for real in checkpoint 4.

```java
@Entity
class Note {
    @Id Long id;
    String text;
    @Version Long version;   // Hibernate runs: UPDATE ... WHERE id=? AND version=?
}
```

**Mini example for `Clock`.** iOS comparison: this is like passing a `() -> Date` closure into a class so a unit test can control time.

```java
Clock real  = Clock.systemUTC();
Clock fixed = Clock.fixed(Instant.parse("2026-01-01T10:00:00Z"), ZoneOffset.UTC);
Instant now = Instant.now(fixed);   // always 10:00:00, great for tests
```

Now the project files.

`model/TripStatus.java`:

```java
package com.sunbreathingcode.ride_hailing_service.model;

public enum TripStatus {
    REQUESTED, MATCHED, DRIVER_ARRIVED, IN_PROGRESS, COMPLETED, CANCELLED
}
```

`model/Trip.java`:

```java
package com.sunbreathingcode.ride_hailing_service.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "trip")
public class Trip {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID) // Hibernate creates the UUID
    private UUID id;

    @Column(name = "rider_id", nullable = false)
    private String riderId;

    @Column(name = "driver_id")
    private String driverId;

    @Enumerated(EnumType.STRING) // store "MATCHED", not 1. Reordering the enum later can't corrupt data.
    @Column(nullable = false)
    private TripStatus status;

    @Column(name = "pickup_lat", nullable = false)
    private double pickupLat;

    @Column(name = "pickup_lng", nullable = false)
    private double pickupLng;

    @Column(name = "requested_at", nullable = false)
    private Instant requestedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected Trip() {
        // JPA needs a no-argument constructor to build objects from rows
    }

    public Trip(String riderId, double pickupLat, double pickupLng, Instant now) {
        this.riderId = riderId;
        this.pickupLat = pickupLat;
        this.pickupLng = pickupLng;
        this.status = TripStatus.REQUESTED;
        this.requestedAt = now;
        this.updatedAt = now;
    }

    public UUID getId() { return id; }
    public String getRiderId() { return riderId; }
    public String getDriverId() { return driverId; }
    public TripStatus getStatus() { return status; }
    public double getPickupLat() { return pickupLat; }
    public double getPickupLng() { return pickupLng; }
    public Instant getRequestedAt() { return requestedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Long getVersion() { return version; }
}
```

There are no setters yet. We add behavior in checkpoints 4 and 5 and nothing before.

`config/ClockConfig.java`:

```java
package com.sunbreathingcode.ride_hailing_service.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration // a class that declares beans
public class ClockConfig {

    @Bean // Spring calls this once and shares the result
    public Clock clock() {
        return Clock.systemUTC();
    }
}
```

### Step 5: run

```bash
docker compose up -d
docker compose ps
./mvnw spring-boot:run
```

Look for these lines in the log:
- `Successfully applied 1 migration to schema "public", now at version v1`
- `Started RideHailingServiceApplication`

Stop the app with Ctrl+C. Your existing `contextLoads` test now needs the containers running. Testcontainers (self-starting test containers) comes in checkpoint 2 for Redis and checkpoint 4 for Postgres.

## Verify

| Check          | Command                                                                                                                             | Expected                                              |
| -------------- | ----------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------- |
| Containers up  | `docker compose ps`                                                                                                                 | `ride-postgres` and `ride-redis` both `running`       |
| Redis alive    | `docker exec ride-redis redis-cli ping`                                                                                             | `PONG`                                                |
| Table shape    | `docker exec ride-postgres psql -U ridehailing -d ridehailing -c '\d trip'`                                                         | 9 columns, primary key on `id`, the check constraint  |
| Flyway history | `docker exec ride-postgres psql -U ridehailing -d ridehailing -c 'select version, description, success from flyway_schema_history'` | one row: `1 \| create trip \| t`                      |
| App starts     | `./mvnw spring-boot:run`                                                                                                            | `Started RideHailingServiceApplication`, no exception |
| Test passes    | `./mvnw test` (with containers up)                                                                                                  | `contextLoads` passes                                 |

## Experiment (2 minutes): edit a migration that already ran
1. Add a blank line or a `-- comment` anywhere in `V1__create_trip.sql`. Don't change any SQL.
2. Run `./mvnw spring-boot:run`.
3. Read the error. Expect `Migration checksum mismatch for migration version 1`, and the app refuses to start.
4. Undo your edit and start again. It works.

This shows why we never edit a migration after it has run: Flyway compares fingerprints on every start. To change the schema, add `V2__...sql`.

## Interview points
- "Hibernate can generate schemas, but production schema changes must be reviewed, versioned and identical in every environment. So Flyway owns the schema and Hibernate only validates it."
- "Flyway stores each applied migration and a checksum, so history can't change silently and new environments replay the same steps."
- "`ddl-auto=validate` turns schema drift into a startup failure instead of a runtime surprise."
- "`open-in-view=false` stops a request from holding a DB connection while the response renders, and exposes lazy-loading mistakes early."
- "I inject a `Clock` so time-based rules, like 'a driver unseen for 30 seconds is stale', can be tested without sleeping."

**Likely follow-up:** "How would you rename a column with zero downtime?"
**Short answer:** Use expand and contract. Add the new column in one migration and write to both columns. Backfill old rows, then switch reads to the new column. Drop the old column in a later release. Each step works with both the old and the new app version running.

## Check questions (answer in your own words)
1. Why do we use `ddl-auto=validate` with Flyway instead of letting Hibernate update the schema?
2. If a teammate fixes a typo inside `V1__create_trip.sql` after it already ran on staging, what happens, and what should they do instead?

## Do-not-forget
- Containers must be running for `./mvnw test` and `spring-boot:run`, until Testcontainers arrives in checkpoints 2 and 4.
- Redis is running but unused until checkpoint 2.
- `docker compose down -v` wipes the Postgres volume, so Flyway replays V1 on the next start.
- The password in `application.properties` is dev only. Real secrets come from the environment.
- `Trip` has no setters or logic yet. Matching is checkpoint 4 and transitions are checkpoint 5.
- Lombok is in your pom but unused. Say if you want it removed.

Tell me your answers to the three prediction questions, then run the steps and tell me how it went. When you're ready, say "next".