# Gaps in understanding

1. After the first successful start, which tables will exist in the database? 
- My answer: I am not sure about this.
- Actual answer: 
	- Flyway creates trip by running V1__create_trip.sql.
	- Flyway also creates flyway_schema_history itself, to record which migrations ran and their checksums.
	- Hibernate creates nothing.

2. What happens if you start the app while the containers are stopped? 
- My answer: The exception will occur that cannot reach the docker daemon.
- Actual answer:
	- The error isn't about the Docker daemon, though. The app never talks to Docker. It talks to Postgres at localhost:5434.
	- With the containers stopped, nothing listens on that port.
	- Startup fails with Connection to localhost:5434 refused, a PSQLException wrapped in a Hikari or Flyway error.
	- You get the Docker daemon error only when you run docker compose while Docker Desktop is off.

3. Imagine the entity has a field with no column in the table. What happens at startup? 
- My answer: The field with not column in the table will be ignored while creating the table.
- Actual answer:
Your answer is true for `ddl-auto=update` or create, where Hibernate builds tables. We use validate, and validate never creates or changes anything.
	- Hibernate compares the entity to the table.
	- If a field has no matching column, startup fails with SchemaManagementException: Schema-validation: missing column [x] in table [trip].
	- The reverse is allowed. A column with no Java field passes validation, so validation is one-directional.
	- Say it this way: "Flyway owns the schema, and Hibernate is the inspector that refuses to start on a mismatch."

4. Who creates the `trip` table in our setup, and what is Hibernate's job?
- Flyway creates the table by running our SQL file. Spring Boot just starts Flyway. Hibernate's job in our setup is only to validate, meaning compare the entity to the table. What we described, Hibernate generates table at runtime, is `ddl-auto=update`, which we deliberately don't use.

5. A teammate asks, What exactly changed in the database between last week and today? With Flyway, where do you look? With Hibernate update, where do you look?
- Flyway has a table, `flyway_schema_history`, with one row per migration (version, description, checksum, time applied). Plus the V*.sql files are in Git. With Hibernate update there is no record of what it changed. You could only compare databases by hand.

6. Hibernate update can add a column. What do you think it does when you rename one?
- I guess it simply adds one new column on top and keeps the old data of old column as it is. 
- Actual answer: It adds the new column and leaves the old one with its data. Nothing is copied, so the app sees empty values. A rename needs a hand-written migration.

7. What did Flyway store when it first ran V1, and what did it compare on the next start?
- I guess Flyway stores the table and their columns in V1, and on next start it will simply compare all columns if anything is changed in next start. 
- Actual answer: Flyway doesn't store tables or columns. It stores the version, description and a checksum of the file's text. On the next start it recomputes the checksum of each file that already ran and compares. It never inspects the tables.

8. What did you see when you edited the file? How did the app behave?
- I did not edit the file. I wrote it once and kept it as it is.

9. If the table needs a change, what kind of file would you add?
- I will add a separate sql file with a prefix V2.
- Actual answer: V2__description.sql

10. Why validate with Flyway instead of Hibernate update?
- Flyway owns the schema. It runs versioned SQL files in order, keeps a history, and every environment gets the same changes. Hibernate only compares the entity to the table, and it refuses to start if they disagree. update can add things but can't safely rename or drop. It leaves no history, so nobody can review or reproduce what happened.

11. A teammate edits V1 after it ran on staging.
- Flyway saves a checksum of V1 when it first ran. At the next start it recalculates the checksum from the edited file and finds it differs. It stops with Migration checksum mismatch, and the app won't start, even if the edit was only a typo. The teammate should undo the edit and put the change in a new file, V2__fix_something.sql. Applied history must never change.

12. A driver sends the same valid update twice. How many entires for that driver end up in `drivers:geo:` one or two?
- There will be only one entry since Redis maintains a HashMap to store location updates.

13. What HTTP status do you expect for a valid update, and what for "lat":200?
- For valid update we can give 200 without any response body.

14. Redis GEOADD takes the arguments as (latitude, longitude), or (longitude, latitude)?
- You wrote in the above description that Redis expects (longitude, latitude) because iOS CCLocationManager gives the opposite and that will not be acceptable for Redis.