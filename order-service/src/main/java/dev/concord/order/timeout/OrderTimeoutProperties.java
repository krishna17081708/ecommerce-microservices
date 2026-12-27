package dev.concord.order.timeout;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Stuck-order checker tuning, under {@code concord.order.timeout} (decision D3).
 *
 * @param pendingTimeout   an order still PENDING after this long is cancelled with reason TIMEOUT. Too short cancels
 *                         orders that were about to succeed (and makes Payment refund them); too long leaves stock
 *                         reserved and the customer waiting.
 * @param batchSize        at most this many orders per check, so one run never holds the database for long.
 * @param checkerEnabled   turn the background checker off (tests call {@link OrderTimeoutService} directly).
 */
@ConfigurationProperties("concord.order.timeout")
public record OrderTimeoutProperties(
        @DefaultValue("2m") Duration pendingTimeout,
        @DefaultValue("100") int batchSize,
        @DefaultValue("true") boolean checkerEnabled) {
}
