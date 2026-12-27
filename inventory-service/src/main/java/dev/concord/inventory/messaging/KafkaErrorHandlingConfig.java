package dev.concord.inventory.messaging;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * What happens when the listener throws.
 *
 * <ul>
 *   <li>Temporary problems (database briefly down, deadlock victim): retry the same record with growing pauses
 *       (1 s, 2 s, 4 s … capped at 30 s) for up to 5 minutes. The partition waits meanwhile, which keeps events of
 *       one order in order.</li>
 *   <li>Unreadable JSON can never succeed, so it is not retried.</li>
 * </ul>
 * After that the record is logged and skipped. Known gap until M4: a skipped event is only in the log; M4 sends it to a
 * dead-letter topic instead so it can be inspected and replayed.
 */
@Configuration
public class KafkaErrorHandlingConfig {

    @Bean
    DefaultErrorHandler kafkaErrorHandler() {
        ExponentialBackOff backOff = new ExponentialBackOff(1_000, 2.0);
        backOff.setMaxInterval(30_000);
        backOff.setMaxElapsedTime(300_000);
        DefaultErrorHandler handler = new DefaultErrorHandler(backOff);
        handler.addNotRetryableExceptions(JacksonException.class, IllegalArgumentException.class);
        return handler;
    }
}
