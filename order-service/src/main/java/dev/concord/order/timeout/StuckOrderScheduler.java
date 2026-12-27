package dev.concord.order.timeout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Runs the stuck-order check in the background (its own class for the same proxy reason as the outbox scheduler). */
@Component
@ConditionalOnProperty(prefix = "concord.order.timeout", name = "checker-enabled", havingValue = "true",
        matchIfMissing = true)
public class StuckOrderScheduler {

    private static final Logger log = LoggerFactory.getLogger(StuckOrderScheduler.class);

    private final OrderTimeoutService timeoutService;

    public StuckOrderScheduler(OrderTimeoutService timeoutService) {
        this.timeoutService = timeoutService;
    }

    @Scheduled(fixedDelayString = "${concord.order.timeout.check-interval-ms:10000}")
    public void check() {
        try {
            int cancelled = timeoutService.cancelStuckOrders(Instant.now());
            if (cancelled > 0) {
                log.warn("Stuck-order check cancelled {} order(s)", cancelled);
            }
        } catch (RuntimeException e) {
            log.warn("Stuck-order check failed, will try again next interval: {}", e.getMessage());
        }
    }
}
