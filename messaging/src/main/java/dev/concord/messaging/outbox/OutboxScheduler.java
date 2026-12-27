package dev.concord.messaging.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls the outbox in the background. It lives in its own class because Spring's {@code @Transactional} only works
 * when a method is called through the Spring proxy: calling {@code publishBatch()} from inside OutboxPublisher itself
 * would silently run without a transaction.
 */
@Component
@ConditionalOnProperty(prefix = "concord.outbox", name = "scheduler-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxPublisher publisher;
    private final OutboxProperties properties;

    public OutboxScheduler(OutboxPublisher publisher, OutboxProperties properties) {
        this.publisher = publisher;
        this.properties = properties;
    }

    /** Every poll interval: keep publishing full batches until the outbox is drained. */
    @Scheduled(fixedDelayString = "${concord.outbox.poll-interval-ms:500}")
    public void poll() {
        try {
            while (publisher.publishBatch() == properties.batchSize()) {
                // a full batch means there may be more waiting
            }
        } catch (RuntimeException e) {
            // Nothing is lost: the rows stay unpublished and the next poll retries them.
            log.warn("Outbox publishing failed, will retry on next poll: {}", e.getMessage());
        }
    }
}
