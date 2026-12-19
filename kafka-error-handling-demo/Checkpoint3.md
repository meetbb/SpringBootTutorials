## Checkpoint 3: Happy-path consumer (~7 min)

**Goal:** the app reads messages from `orders` and "charges" them. Everything succeeds in this checkpoint. It sets up the contract that Checkpoints 4–8 build on.

### Step 1: `service/PaymentService.java`
A stub for now. In Checkpoint 4 it becomes the thing that fails on purpose.

```java
package com.sunbreathingcode.kafka_error_handling_demo.service;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    public void charge(OrderEvent event) {
        log.info("Charging customer {} amount {} for order {}",
                event.customerId(), event.amount(), event.orderId());
    }
}
```

### Step 2: `consumer/OrderConsumer.java`

```java
package com.sunbreathingcode.kafka_error_handling_demo.consumer;

import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import com.sunbreathingcode.kafka_error_handling_demo.producer.OrderProducer;
import com.sunbreathingcode.kafka_error_handling_demo.service.PaymentService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class OrderConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderConsumer.class);

    private final PaymentService paymentService;

    public OrderConsumer(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @KafkaListener(topics = OrderProducer.ORDERS_TOPIC, groupId = "order-processor")
    public void onOrder(ConsumerRecord<String, OrderEvent> record) {
        log.info("Received key={} partition={} offset={}",
                record.key(), record.partition(), record.offset());
        paymentService.charge(record.value());
    }
}
```

**What each piece means:**
- **`@KafkaListener`**: Spring starts a background thread running the poll loop (ask the broker for a batch, call your method for each record, commit the bookmark). You never write that loop.
- **`groupId`**: the consumer group's name. The committed offsets are stored per group, so a different group would get its own copy of every message. It matches the property you already set, but stating it here makes the code self-explanatory.
- **`ConsumerRecord`** is the raw Kafka envelope. It gives you the key, partition and offset as well as `value()`, which is your deserialized `OrderEvent`. We use it here for visibility and to keep later checkpoints simple.

### Step 3: Run and verify
```bash
./mvnw spring-boot:run
```

**1. The old messages arrive first.** The orders you sent in Checkpoint 2 are still in the log. Your group has no bookmark yet, and `auto-offset-reset=earliest` tells it to start from offset 0. You should see `Received ...` and `Charging ...` lines for each one.

**2. Restart the app** and send nothing. Nothing is re-processed. The group committed its offset after the first run, so it resumed where it left off. This is the most important thing to understand about Kafka consumers.

**3. Send new orders** and watch them arrive live:
```bash
for i in 1 2 3 4 5; do
  curl -s -X POST localhost:8080/orders -H 'Content-Type: application/json' \
    -d "{\"orderId\":\"o-$i\",\"customerId\":\"c-1\",\"amount\":50,\"scenario\":\"OK\"}"
done
```
Check that the `partition` in the consumer log matches the producer's log for the same key.

**4. See the bookmark itself:**
```bash
docker exec kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group order-processor
```
The `CURRENT-OFFSET` column is the bookmark, and `LAG` should be 0, meaning you're fully caught up.

### The idea to take away
Spring's default ack mode commits the offset **after your listener method returns normally**. If the method **throws**, the offset is not committed. "Throwing an exception means *I did not process this*." Everything after this point is about deciding what to do with a message that threw.

### Be ready to explain
1. What is a consumer group, and why does restart not re-read everything? (The group's committed offset is stored in Kafka.)
2. What would happen with 2 instances of this app running? (They share the group, and the 3 partitions are split between them.)