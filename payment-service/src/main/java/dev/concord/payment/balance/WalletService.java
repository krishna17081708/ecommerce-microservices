package dev.concord.payment.balance;

import dev.concord.events.UserEventEnvelope;
import dev.concord.events.UserRegistered;
import dev.concord.messaging.inbox.ProcessedEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Opens a wallet when Auth reports a new account ({@code UserRegistered}, M8.5).
 *
 * <p>Two layers make it safe to see the same event many times (Kafka delivers at least once):
 * <ol>
 *   <li>the inbox ({@code processed_events}): a redelivered event id is skipped;</li>
 *   <li>{@code INSERT IGNORE} on the {@code customer_balances} primary key: even a different event for a customer who
 *       already has a wallet (a demo user, or a replay with new ids) can never reset or top up a balance.</li>
 * </ol>
 * No outbox event: nothing else in the system needs to know a wallet was opened.
 */
@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    private final CustomerBalanceRepository balances;
    private final ProcessedEvents processedEvents;
    private final WalletProperties welcome;

    public WalletService(CustomerBalanceRepository balances, ProcessedEvents processedEvents, WalletProperties welcome) {
        this.balances = balances;
        this.processedEvents = processedEvents;
        this.welcome = welcome;
    }

    /** Returns true if a wallet was opened, false for a duplicate event or an existing wallet. */
    @Transactional
    public boolean handleUserRegistered(UserEventEnvelope<UserRegistered> event) {
        if (!processedEvents.firstTime(event.eventId(), event.eventType())) {
            log.info("Duplicate {} {} for user {} ignored", event.eventType(), event.eventId(), event.userId());
            return false;
        }
        String customerId = event.payload().userId();
        if (customerId == null || customerId.isBlank() || customerId.length() > 64) {
            throw new IllegalArgumentException("UserRegistered " + event.eventId() + " has no usable user id");
        }
        if (balances.openIfAbsent(customerId, welcome.balance(), welcome.currency(), Instant.now()) == 1) {
            log.info("Opened wallet for new customer {} with {} {}", customerId, welcome.balance(), welcome.currency());
            return true;
        }
        log.info("Customer {} already has a wallet; left unchanged", customerId);
        return false;
    }
}
