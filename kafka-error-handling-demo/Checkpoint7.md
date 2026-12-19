# Checkpoint 7: Poison pill / deserialization errors (~7 min)

**Goal:** a message that isn't valid JSON must not block the partition. It should be parked on the DLT like every other failure.

### Step 1: reproduce the problem first (so you feel it)
You've already seen this accidentally in Checkpoint 3. Do it on purpose, with the app running as it is now:

```bash
echo 'o-9:this is not json' | docker exec -i kafka /opt/kafka/bin/kafka-console-producer.sh \
  --topic orders --bootstrap-server localhost:9092 \
  --property parse.key=true --property key.separator=:
```
Watch the app log. You'll get `Error deserializing VALUE ... If needed, please seek past the record`, repeated over and over for the same offset. Send an `OK` order afterwards and notice it **never gets processed** if it lands on the same partition. Stop the app.

**Why:** deserialization happens inside Kafka's `poll()`, *before* your listener or error handler runs. No exception ever reaches `DefaultErrorHandler`, so the consumer can't move its bookmark past the bad record. One bad message blocks that partition forever.

> The garbage is now stuck in your `orders` topic. It's harmless after Step 2, because the fix will route it to the DLT the first time the app reads it.

### Step 2: `application.properties`
Replace the `value-deserializer` line and add one line:

```properties
spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.ErrorHandlingDeserializer
spring.kafka.consumer.properties.spring.deserializer.value.delegate.class=org.springframework.kafka.support.serializer.JacksonJsonDeserializer
```
Keep your `trusted.packages` line unchanged.

**What it does:** `ErrorHandlingDeserializer` wraps your real JSON deserializer. If the delegate throws, it doesn't crash the poll. It hands the container a record with `null` as its value, plus the exception and the original bytes in headers. From there the normal error-handler path applies. Spring treats `DeserializationException` as **not retryable**, so there's one attempt and then the recoverer runs.

### Step 3: a second template in `KafkaErrorHandlingConfig`
There's a catch I found in testing. After Step 2 alone, the bad message *does* reach the DLT, but with the wrong content. The recoverer republishes the raw bytes through your JSON serializer, which re-encodes them as a base64 string: `"dGhpcyBpcyBub3QganNvbg=="`. That's **not the original message**, so you can't replay it.

The fix is to give the recoverer a second template that writes raw bytes. Replace the start of your `errorHandler` method:

New imports:
```java
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
```

The method:
```java
@Bean
public DefaultErrorHandler errorHandler(KafkaTemplate<String, OrderEvent> jsonTemplate,
                                        KafkaProperties kafkaProperties) {

    // a second template that writes raw bytes, with no JSON encoding
    Map<String, Object> bytesConfig = kafkaProperties.buildProducerProperties();
    bytesConfig.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    KafkaTemplate<String, byte[]> bytesTemplate =
            new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(bytesConfig));

    // order matters: use the bytes template when the value is byte[], otherwise the JSON one
    Map<Class<?>, KafkaOperations<?, ?>> templates = new LinkedHashMap<>();
    templates.put(byte[].class, bytesTemplate);
    templates.put(Object.class, jsonTemplate);

    DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
            templates,                                                  // <-- map, not a single template
            (record, ex) -> new TopicPartition(record.topic() + ".DLT", record.partition()));

    // ... the rest (backOff, DefaultErrorHandler, not-retryable, retry listener) stays as it is
}
```

**What it does:** for ordinary failures the record value is an `OrderEvent` and goes through the JSON template. For a deserialization failure the recoverer swaps in the **original raw bytes**, picks the `byte[]` template, and writes them untouched.

### Step 4: run and verify
Restart the app. The garbage message from Step 1 gets consumed on startup. Then send a good order:

```bash
curl -s -X POST localhost:8080/orders -H 'Content-Type: application/json' \
  -d '{"orderId":"ok-5","customerId":"c","amount":5,"scenario":"OK"}'
```

**You're done when:**
- the app logs **one** failed attempt, not a loop
- `ok-5` is processed
- the DLT has a record whose value is the exact text `this is not json`:
```bash
docker exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic orders.DLT --from-beginning \
  --property print.key=true --property print.headers=true
```
Look for the header `kafka_dlt-exception-fqcn:...DeserializationException`.

### Design decisions and trade-offs
- **Poison pill vs business failure:** a business failure happens in your code. A poison pill happens before your code, in the client's poll loop. They need different mechanisms.
- **Why "skip to DLT" and not "fail the app":** one corrupt message shouldn't stop a whole partition. The trade-off is that you must watch the DLT. A sudden burst of deserialization errors usually means a **producer deployed an incompatible schema**, which is a bug to fix, not noise to ignore.
- **Raw bytes in the DLT:** keeping the original bytes lets you inspect them or replay them after fixing the consumer. That's why the second template is worth the extra lines.

### Plain-English line for the interview
> "Deserialization happens before my code runs, so a corrupt message can't be skipped by normal error handling. I wrap the deserializer in `ErrorHandlingDeserializer`, which turns the failure into a regular record-with-error, so the same retry and dead-letter policy applies. I also make sure the dead-letter publisher writes the original bytes, so nothing is altered."

### Be ready to explain
1. Why couldn't `DefaultErrorHandler` catch the deserialization error before?
2. Why is a deserialization error not retried?
3. What does a spike of DLT records from deserialization usually indicate?