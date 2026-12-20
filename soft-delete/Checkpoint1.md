## Checkpoint 1: Project setup, Postgres and the schema

**Recap:** There's nothing to recap yet. We've agreed on the plan in `IMPLEMENTATION_MAP.md`. I haven't touched any files, as you asked in `CLAUDE.md`. I'm assuming the defaults from the map: Maven, Java 21, Postgres on port 5433, Flyway, and package `com.meet.softdelete`.

**What we'll do**
1. Generate the skeleton.
2. Start Postgres with Docker.
3. Write the first Flyway migration with both tables and the partial indexes.
4. Configure the app and run it.

### Step 1: Generate the project

Go to start.spring.io and set:
- Project: Maven, Language: Java 21
- Group `com.sunbreathingcode`, Artifact `soft-delete`
- Dependencies: **Spring Web, Spring Data JPA, PostgreSQL Driver, Flyway Migration, Validation**

**Trade-off:** In the file-upload project we added one dependency per checkpoint. Here we add them all now. JPA with no datasource won't start, and Flyway and JPA depend on each other, so a half-added setup would give you a broken app at checkpoint 1. Constructors will be hand-written later, so skip Lombok.

### Step 2: Package layout

Create these empty packages under `com.sunbreathingcode.soft-delete`:

```
controller   // HTTP layer
service      // business logic, transactions
model        // JPA entities
repository   // DB access
exception    // custom exceptions and the global handler
config       // Clock bean and similar
job          // the purge job (Checkpoint 7)
```

### Step 3: Postgres

Create `docker-compose.yml` in the project root, next to `pom.xml`:

```yaml
services:
  postgres:
    image: postgres:16
    environment:
      POSTGRES_DB: softdelete
      POSTGRES_USER: softdelete
      POSTGRES_PASSWORD: softdelete
    ports:
      - "5433:5432"
    volumes:
      - pgdata:/var/lib/postgresql/data

volumes:
  pgdata:
```

Run `docker compose up -d`. Port 5433 avoids a clash with other projects. If the secure-file-upload Postgres is still running on 5433, stop it first or pick another port.

### Step 4: Configuration

In `src/main/resources/application.properties`:

```properties
spring.datasource.url=jdbc:postgresql://localhost:5433/softdelete
spring.datasource.username=softdelete
spring.datasource.password=softdelete

spring.jpa.hibernate.ddl-auto=validate
spring.jpa.open-in-view=false
```

- `ddl-auto=validate`: Hibernate creates nothing. At startup it checks that your entities match the tables Flyway made, and fails fast if they drift. That is the opposite of `update` in file-upload, and it's deliberate: here the schema is part of the design.
- `open-in-view=false`: same reason as before, no DB connection held for the whole request.
- Credentials are hard-coded for learning only.

### Step 5: The migration

Create the folder `src/main/resources/db/migration/` and the file `V1__init.sql`. The name format matters: capital `V`, version, **two** underscores, description.

```sql
CREATE TABLE project (
    id          UUID PRIMARY KEY,
    name        VARCHAR(100) NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,
    deleted_at  TIMESTAMPTZ,
    deleted_by  VARCHAR(100)
);

CREATE TABLE task (
    id          UUID PRIMARY KEY,
    project_id  UUID         NOT NULL REFERENCES project (id),
    title       VARCHAR(200) NOT NULL,
    done        BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at  TIMESTAMPTZ  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,
    deleted_at  TIMESTAMPTZ,
    deleted_by  VARCHAR(100)
);

-- Names are unique only among NON-deleted projects
CREATE UNIQUE INDEX uq_project_name_active
    ON project (lower(name))
    WHERE deleted_at IS NULL;

-- Reads always add "deleted_at IS NULL", so the index mirrors it
CREATE INDEX idx_task_project_active
    ON task (project_id)
    WHERE deleted_at IS NULL;
```

Notes:
- `deleted_at` and `deleted_by` are nullable on purpose. `NULL` means "active".
- `TIMESTAMPTZ` stores an exact instant. It maps cleanly to Java's `Instant`.
- The IDs have no default, because the app will generate the UUIDs.
- The foreign key stays valid after a soft delete, because we never remove parent rows. It starts to matter at purge time (Checkpoint 7).
- **Never edit `V1` after it has run.** Flyway stores a checksum and refuses to start if the file changes. For a later change, add `V2__...sql`. While learning, if you need a reset: `docker compose down -v` and start again.

### Step 6: Run and verify

Start the app, either with `./mvnw spring-boot:run` or from IntelliJ. It will start and then stay idle, since we have no endpoints yet.

| Check                                                                           | Expected                                                                                           |
| :------------------------------------------------------------------------------ | :------------------------------------------------------------------------------------------------- |
| App log                                                                         | A line like `Successfully applied 1 migration to schema "public"`                                  |
| `docker compose exec postgres psql -U softdelete -d softdelete -c '\d project'` | Both partial indexes are listed. `uq_project_name_active` should show `WHERE (deleted_at IS NULL)` |
| `... -c 'SELECT version, description, success FROM flyway_schema_history;'`     | One row: version 1, `init`, `t`                                                                    |
| Restart the app                                                                 | No migration is applied again                                                                      |

**Quick experiment (30 seconds, worth doing):** the point of the partial index is that it ignores deleted rows. In psql:

```sql
INSERT INTO project VALUES (gen_random_uuid(), 'Alpha', now(), now(), NULL, NULL);
INSERT INTO project VALUES (gen_random_uuid(), 'alpha', now(), now(), NULL, NULL);          -- fails: duplicate
INSERT INTO project VALUES (gen_random_uuid(), 'Beta',  now(), now(), now(), 'me');
INSERT INTO project VALUES (gen_random_uuid(), 'Beta',  now(), now(), NULL, NULL);          -- succeeds
```

The second insert fails because `lower(name)` makes the check case-insensitive. The fourth succeeds because the first "Beta" is deleted. Delete these rows afterwards with `TRUNCATE task, project;`.

**Interview points for this checkpoint**
- Why Flyway and `validate` instead of `ddl-auto=update`: schema changes are versioned, reviewed and repeatable, and Hibernate can't express partial indexes.
- Why a partial index instead of a normal unique one: it keeps the uniqueness rule correct under concurrent requests without any application code.