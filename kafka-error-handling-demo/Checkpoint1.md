## Checkpoint 1: Setup and broker (~7 min)

### Step 1: `docker-compose.yml` (project root)

```yaml
services:
  kafka:
    image: apache/kafka:3.9.0
    container_name: kafka
    ports:
      - "9092:9092"
    environment:
      KAFKA_NODE_ID: 1
      KAFKA_PROCESS_ROLES: broker,controller
      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@localhost:9093
      KAFKA_LISTENERS: PLAINTEXT://:9092,CONTROLLER://:9093
      KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://localhost:9092
      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
      KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
      KAFKA_INTER_BROKER_LISTENER_NAME: PLAINTEXT
      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1
```

For each setting:
- **KRaft** (`PROCESS_ROLES: broker,controller`): the broker manages its own metadata, so no ZooKeeper.
- **`ADVERTISED_LISTENERS`**: the address the broker tells clients to connect back to. Your app runs on the host, so it must be `localhost:9092`. If this is wrong you get "connection refused" or an unresolvable hostname, even though the port is open.
- **Replication factor 1**: we have one broker, so internal topics can't be replicated.

### Step 2: `application.properties`
Add these to the existing `spring.application.name` line:

| Property                                                        | Value                                                      | Why                                                                   |
| --------------------------------------------------------------- | ---------------------------------------------------------- | --------------------------------------------------------------------- |
| `spring.kafka.bootstrap-servers`                                | `localhost:9092`                                           | Where the first connection goes.                                      |
| `spring.kafka.consumer.group-id`                                | `order-processor`                                          | The consumer group's identity, which is where the bookmark is stored. |
| `spring.kafka.consumer.auto-offset-reset`                       | `earliest`                                                 | A new group starts at the beginning, not "now".                       |
| `spring.kafka.producer.key-serializer`                          | `org.apache.kafka.common.serialization.StringSerializer`   | Key is the `orderId`.                                                 |
| `spring.kafka.consumer.key-deserializer`                        | `org.apache.kafka.common.serialization.StringDeserializer` | Matching deserializer.                                                |
| `spring.kafka.producer.value-serializer`                        | the Jackson JSON serializer                                | See the note below.                                                   |
| `spring.kafka.consumer.value-deserializer`                      | the Jackson JSON deserializer                              | See the note below.                                                   |
| `spring.json.trusted.packages` or the Spring Kafka 4 equivalent | `com.sunbreathingcode.kafka_error_handling_demo.*`         | Without it, Spring refuses to deserialize your class.                 |

**The value (de)serializer class names are the one risky part.** Spring Kafka 4 uses Jackson 3, and `JsonSerializer` is deprecated in favor of `JacksonJsonSerializer`. In IntelliJ, type `JacksonJson` in the `org.springframework.kafka.support.serializer` package and see what autocompletes. The exact trusted-packages property name may also differ, so check there too.

**Time-box:** if the JSON classes cost you more than 5 minutes, switch to `StringSerializer`/`StringDeserializer` for values. Then you convert JSON to `OrderEvent` yourself in the listener. The error-handling lessons stay the same. Checkpoint 7 would then be done differently, so tell me if you go that way.

### Step 3: Topic config class
Create `config/KafkaConfig.java` in `com.sunbreathingcode.kafka_error_handling_demo`:
- Annotate it with `@Configuration`.
- Add two `@Bean` methods returning `NewTopic`. You can build them with `TopicBuilder.name("orders").partitions(3).replicas(1).build()`.
- The topics are `orders` and `orders.DLT`, 3 partitions each.

**Why 3 partitions:** that's the maximum number of consumers in one group that can work in parallel, and order is guaranteed only within a partition. **Why the DLT also gets 3:** the dead-letter publisher writes a failed record to the *same partition number* it came from. We'll hit this in Checkpoint 6.

Spring Boot's `KafkaAdmin` creates these topics at startup if they don't exist.

### Step 4: Run and verify
```bash
docker compose up -d
./mvnw spring-boot:run
docker exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
docker exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --describe --topic orders
```

**You're done when:**
- the app starts without connection warnings
- `--list` shows `orders` and `orders.DLT`
- `--describe` shows `PartitionCount: 3`

### Be ready to explain
1. What does `auto-offset-reset` do, and why `earliest`? It only applies to a group id with no committed offset. Once a bookmark exists, it's ignored.
2. Why does the broker need an advertised address, not just an open port?