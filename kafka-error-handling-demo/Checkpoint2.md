Two lines are still missing from `application.properties`, so add them before you start. You don't need them to send a message, but without them the consumer in Checkpoint 3 will fail:

```properties
spring.kafka.consumer.key-deserializer=org.apache.kafka.common.serialization.StringDeserializer
spring.json.trusted.packages=com.sunbreathingcode.kafka_error_handling_demo.*
```

## Checkpoint 2: Producer and REST endpoint (~8 min)

**Goal:** `POST /orders` puts a message on the `orders` topic, and your logs show which partition and offset it landed on. Nothing consumes it yet.

Package: `com.sunbreathingcode.kafka_error_handling_demo`. Following your saved preference, write constructor injection by hand and don't use `@RequiredArgsConstructor`.

### Step 1: `model/OrderEvent`
A Java `record` with four fields:

| Field        | Type         | Purpose                                                                |
| ------------ | ------------ | ---------------------------------------------------------------------- |
| `orderId`    | `String`     | Business id. It becomes the Kafka **key**.                             |
| `customerId` | `String`     | Just data.                                                             |
| `amount`     | `BigDecimal` | Money is never `double`.                                               |
| `scenario`   | `String`     | Our remote control for failures later: `OK`, `TRANSIENT` or `INVALID`. |

A record works well for events because it's immutable, and an event is a fact about the past that shouldn't be changed.

### Step 2: `producer/OrderProducer` (`@Service`)
- Constructor-inject `KafkaTemplate<String, OrderEvent>`. Spring Boot auto-creates it from your properties.
- One method, `publish(OrderEvent event)`, that calls `kafkaTemplate.send("orders", event.orderId(), event)`. The arguments are topic, **key**, value.
- `send` is **asynchronous** and returns a `CompletableFuture<SendResult<...>>`. Attach `.whenComplete((result, ex) -> ...)`:
  - on success, log `result.getRecordMetadata().partition()` and `.offset()`
  - on failure, log the error
- Move the `"orders"` string into a constant. You'll use it again for the consumer.

```java
package com.sunbreathingcode.kafka_error_handling_demo.producer;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
public class OrderProducer {

    public static final String ORDERS_TOPIC = "orders";

    private static final Logger log = LoggerFactory.getLogger(OrderProducer.class);

    private final KafkaTemplate<String, OrderEvent> kafkaTemplate;

    public OrderProducer(KafkaTemplate<String, OrderEvent> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    public void publish(OrderEvent event) {
        kafkaTemplate.send(ORDERS_TOPIC, event.orderId(), event)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("Failed to publish order {}", event.orderId(), ex);
                    } else {
                        log.info("Sent order {} -> partition {}, offset {}",
                                event.orderId(),
                                result.getRecordMetadata().partition(),
                                result.getRecordMetadata().offset());
                    }
                });
    }
}
```

### Step 3: `controller/OrderController` (`@RestController`)
- `POST /orders` takes `@RequestBody OrderEvent`, calls the producer, and returns `ResponseEntity.accepted().build()` (HTTP 202).
- Constructor-inject `OrderProducer`.

### Step 4: Run and verify
```bash
./mvnw spring-boot:run
```
In a second terminal:
```bash
curl -i -X POST localhost:8080/orders -H 'Content-Type: application/json' \
  -d '{"orderId":"o-1","customerId":"c-1","amount":50,"scenario":"OK"}'
```
**You're done when:**
- the response is `202`
- the app log shows something like `sent o-1 -> partition 1, offset 0`

Then send the same `o-1` three more times, then `o-2` and `o-3` a few times each. Look at the partition numbers:

- **The same key always lands on the same partition.** `o-1` should keep showing the same partition, and the offset should climb 0, 1, 2, 3.
- Different keys can land on different partitions. With only a few keys you might get collisions, which is normal.

To see the raw message on the broker:
```bash
docker exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic orders --from-beginning \
  --property print.key=true --max-messages 3
```

### Be ready to explain
1. **Why is the key `orderId`?** Kafka hashes the key to pick a partition. Order is only guaranteed within one partition, so all events for one order stay in sequence, while different orders still spread across 3 partitions for parallelism.
2. **Why 202, not 201?** We only know the message was *accepted for processing*, not that it was processed. That's eventual consistency.
3. **Why handle the `send` future?** `send` returns before the broker confirms. Without handling it, a failed publish disappears silently. (Production adds `acks=all` for durability. We'll mention it in the interview, not configure it.)