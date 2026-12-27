package dev.concord.messaging.kafka;

import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * What happens when a {@code @KafkaListener} throws. Shared by every service.
 *
 * <ul>
 *   <li>Temporary problems (database briefly down, deadlock victim, a duplicate-key race that resolves itself on the
 *       next attempt): retry the same record with growing pauses (1 s, 2 s, 4 s … capped at 30 s) for up to 5
 *       minutes ({@link KafkaRetryProperties}). The partition waits meanwhile, which keeps events of one order in
 *       order.</li>
 *   <li>Unreadable JSON and invalid events can never succeed, so they are not retried.</li>
 *   <li>In both cases the record then goes to a <b>dead-letter topic</b>: {@code <topic>.DLT}, same partition number,
 *       same key, value and headers, plus headers saying which exception and where it came from
 *       ({@code kafka_dlt-exception-message}, {@code kafka_dlt-original-offset}, …). The offset is committed and the
 *       partition moves on, so one bad record no longer blocks the orders behind it. Nothing is lost: the record can
 *       be inspected and replayed (admin view in M9).</li>
 * </ul>
 * If publishing to the DLT itself fails (Kafka down), the error handler keeps retrying the original record instead of
 * skipping it.
 */
@Configuration
public class KafkaErrorHandlingConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandlingConfig.class);
    public static final String DLT_SUFFIX = ".DLT";

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaOperations<?, ?> kafka, KafkaRetryProperties retry) {
        ExponentialBackOff backOff = new ExponentialBackOff(retry.initialInterval().toMillis(), retry.multiplier());
        backOff.setMaxInterval(retry.maxInterval().toMillis());
        backOff.setMaxElapsedTime(retry.maxElapsed().toMillis());

        // Destination named explicitly: <topic>.DLT, same partition (so a DLT needs as many partitions as its source).
        // Not left to the library default, which changed between Spring Kafka versions (4.x uses "<topic>-dlt"):
        // a silent rename would send dead records to a topic that doesn't exist.
        DeadLetterPublishingRecoverer toDeadLetter = new DeadLetterPublishingRecoverer(kafka,
                (record, exception) -> new TopicPartition(deadLetterTopic(record.topic()), record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler((record, exception) -> {
            log.error("Giving up on {}-{}@{} (key {}); sending it to {}.DLT: {}", record.topic(), record.partition(),
                    record.offset(), record.key(), record.topic(), rootMessage(exception));
            toDeadLetter.accept(record, exception);
        }, backOff);
        handler.addNotRetryableExceptions(JacksonException.class, IllegalArgumentException.class);
        return handler;
    }

    /** The dead-letter topic for a source topic, e.g. {@code order.events} → {@code order.events.DLT}. */
    public static String deadLetterTopic(String topic) {
        return topic + DLT_SUFFIX;
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
