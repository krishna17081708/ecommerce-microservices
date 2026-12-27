package dev.concord.messaging.kafka;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * What happens when a {@code @KafkaListener} throws. Shared by every service (moved here from Inventory in M3).
 *
 * <ul>
 *   <li>Temporary problems (database briefly down, deadlock victim, a duplicate-key race that will resolve itself on
 *       the next attempt): retry the same record with growing pauses (1 s, 2 s, 4 s … capped at 30 s) for up to 5
 *       minutes. The partition waits meanwhile, which keeps events of one order in order.</li>
 *   <li>Unreadable JSON and invalid events can never succeed, so they are not retried.</li>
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
