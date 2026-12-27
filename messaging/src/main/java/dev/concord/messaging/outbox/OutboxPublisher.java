package dev.concord.messaging.outbox;

import dev.concord.events.EventTypes;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends unpublished outbox rows to Kafka, then marks them published.
 *
 * <p>Order of operations inside one transaction:
 * <ol>
 *   <li>lock up to {@code batchSize} unpublished rows ({@code FOR UPDATE SKIP LOCKED});</li>
 *   <li>send them all to Kafka and wait until Kafka acknowledges every one;</li>
 *   <li>set {@code published_at}; commit.</li>
 * </ol>
 *
 * <p>If the app crashes between steps 2 and 3, the rows are still unpublished after restart and are sent again:
 * a <b>duplicate</b>, never a <b>loss</b>. That is the at-least-once guarantee, and why every consumer must be
 * idempotent (M4). If Kafka is down, step 2 fails, the transaction rolls back, and the rows wait for the next poll.
 *
 * <p>Cost: the row locks and a database connection are held while waiting for Kafka (up to {@code sendTimeout}).
 * A small batch keeps that short.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxRepository repository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final OutboxProperties properties;

    public OutboxPublisher(OutboxRepository repository, KafkaTemplate<String, String> kafkaTemplate,
                           OutboxProperties properties) {
        this.repository = repository;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
    }

    /** Publishes one batch. Returns how many rows were published (0 when there was nothing to do). */
    @Transactional
    public int publishBatch() {
        List<OutboxEvent> batch = repository.lockUnpublished(properties.batchSize());
        if (batch.isEmpty()) {
            return 0;
        }

        // Send everything first, then wait once: much faster than waiting for each message in turn.
        // Rows are sent in id order and the producer is idempotent, so events with the same key keep their order.
        CompletableFuture<?>[] sends = batch.stream().map(this::send).toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(sends).get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OutboxPublishException("interrupted while waiting for Kafka", e);
        } catch (ExecutionException | TimeoutException e) {
            // Rolling back keeps every row of this batch unpublished. Rows Kafka did accept will be sent again.
            throw new OutboxPublishException("Kafka did not acknowledge the batch", e);
        }

        Instant now = Instant.now();
        batch.forEach(event -> event.markPublished(now));
        log.debug("Published {} outbox events", batch.size());
        return batch.size();
    }

    private CompletableFuture<?> send(OutboxEvent event) {
        ProducerRecord<String, String> record =
                new ProducerRecord<>(event.getTopic(), event.getMessageKey(), event.getPayload());
        record.headers().add(EventTypes.HEADER, event.getEventType().getBytes(StandardCharsets.UTF_8));
        return kafkaTemplate.send(record);
    }
}
