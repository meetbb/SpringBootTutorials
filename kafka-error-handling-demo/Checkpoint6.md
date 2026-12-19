# Checkpoint 6: Dead Letter Topic (~8 min)

**Goal:** when a message can't be processed, park it on `orders.DLT` with the reason attached, instead of skipping it and losing it. The main flow keeps moving.

### Step 1: edit your `KafkaErrorHandlingConfig`

Three changes to the existing class: take the `KafkaTemplate` as a parameter, build a recoverer, and pass it to the handler. The changed parts are below.

New imports:
```java
import com.sunbreathingcode.kafka_error_handling_demo.model.OrderEvent;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
```

The bean method:
```java
@Bean
public DefaultErrorHandler errorHandler(KafkaTemplate<String, OrderEvent> kafkaTemplate) {

    // what to do when retries are exhausted: publish the failed record to <topic>.DLT,
    // in the SAME partition number it came from
    DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
            kafkaTemplate,
            (record, ex) -> new TopicPartition(record.topic() + ".DLT", record.partition()));

    ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(3);
    backOff.setInitialInterval(1000L);
    backOff.setMultiplier(2.0);
    backOff.setMaxInterval(10_000L);

    DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);   // <-- recoverer added

    handler.addNotRetryableExceptions(InvalidOrderException.class);
    handler.setRetryListeners(/* unchanged */);
    return handler;
}
```

**What it does:**
- A **recoverer** is the "last resort" action. The handler runs it once retries are used up, or straight away for a not-retryable exception. Previously the last resort was "log and skip". Now it's "publish to the DLT".
- `DeadLetterPublishingRecoverer` copies the original key and value to the DLT. It also adds **headers** describing the failure: original topic, partition, offset, and the exception class, message and stack trace.
- The second argument is the **destination resolver**. I made the DLT name explicit on purpose, and the reason is the next point.

### Gotcha I found while testing (good interview material)
Without the resolver, **this Spring Kafka version names the dead-letter topic `orders-dlt`, not `orders.DLT`.** The first test run published to a topic the broker auto-created with just 1 partition, and `orders.DLT`, the one we declared in Checkpoint 1, stayed empty. Naming it yourself removes the surprise. It also shows why the DLT needs **at least as many partitions as the source topic**: the record goes to the *same partition number*, and a record from partition 2 can't be written to a 1-partition topic.

### Step 2: add one more failure scenario in `PaymentService.charge`
Add this line next to your other scenario checks:
```java
if ("TRANSIENT_FOREVER".equals(event.scenario())) {
    throw new PaymentGatewayTimeoutException("Gateway is down for " + event.orderId());
}
```
It models a transient error that never recovers, so you see what happens when retries run out.

### Step 3: run and verify
Stop the old app, restart, then send:
```bash
post() { curl -s -o /dev/null -X POST localhost:8080/orders -H 'Content-Type: application/json' -d "$1"; }
post '{"orderId":"bad-3","customerId":"c","amount":5,"scenario":"INVALID"}'
post '{"orderId":"down-1","customerId":"c","amount":5,"scenario":"TRANSIENT_FOREVER"}'
sleep 12
post '{"orderId":"ok-3","customerId":"c","amount":5,"scenario":"OK"}'
```

Expected app log:
- `bad-3`: **1 attempt**, then it goes to the DLT.
- `down-1`: **4 attempts** (1s, 2s, then 4s gaps), then it goes to the DLT.
- `ok-3`: `Charged order ok-3`. The consumer is not blocked.

Then read the DLT:
```bash
docker exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic orders.DLT --from-beginning \
  --property print.key=true --property print.partition=true --property print.headers=true
```
You should see two records, `bad-3` and `down-1`. In the headers look for:
- `kafka_dlt-original-topic:orders`
- `kafka_dlt-exception-cause-fqcn:...InvalidOrderException` (or `PaymentGatewayTimeoutException` for `down-1`)
- `kafka_dlt-exception-message` and a long stack trace

The original partition and offset show as unreadable characters because they're binary numbers. That's normal. The `Partition:` number printed by the console consumer matches the original partition.

### Design decision and trade-off
- **Decision:** a DLT changes "lose the message" into "park the message". Nothing is lost, the main topic keeps flowing, and a person or tool can inspect it, fix the cause, and replay.
- **Trade-off:** a DLT only helps if **someone watches it**. An unmonitored DLT is silent data loss with extra steps, so in production you alert on its message count.
- **Trade-off:** the DLT write itself can fail, for example when the broker is unreachable. Then the recoverer fails and the handler redelivers the record instead of committing past it, so the record isn't silently lost. The partition stalls until the DLT is reachable again.

### Be ready to explain
1. What's the difference between a retry and a recovery? (A retry re-runs the listener. A recovery is the final action when retries stop.)
2. Why is the DLT message identical to the original, plus headers? (So it can be replayed as-is after the cause is fixed.)
3. Why must `orders.DLT` have at least 3 partitions?