package dev.concord.payment.messaging;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.OrderCancelled;
import dev.concord.events.StockReserved;
import dev.concord.events.Topics;
import dev.concord.events.UserEventEnvelope;
import dev.concord.events.UserRegistered;
import dev.concord.messaging.kafka.EventRecords;
import dev.concord.payment.balance.WalletService;
import dev.concord.payment.payment.PaymentService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Payment listens to three topics: {@code inventory.events} for {@code StockReserved} (charge), {@code order.events}
 * for {@code OrderCancelled} (refund or marker) and, since M8.5, {@code auth.events} for {@code UserRegistered} (open a
 * wallet). Every other event type on those topics is skipped by header.
 *
 * <p>The offset is committed only after the handler's transaction has committed (ack mode RECORD). If the handler
 * throws, the shared error handler retries the record with backoff.
 */
@Component
public class PaymentEventsListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventsListener.class);
    private static final TypeReference<EventEnvelope<StockReserved>> STOCK_RESERVED = new TypeReference<>() {
    };
    private static final TypeReference<EventEnvelope<OrderCancelled>> ORDER_CANCELLED = new TypeReference<>() {
    };
    private static final TypeReference<UserEventEnvelope<UserRegistered>> USER_REGISTERED = new TypeReference<>() {
    };

    private final PaymentService paymentService;
    private final WalletService walletService;
    private final ObjectMapper objectMapper;

    public PaymentEventsListener(PaymentService paymentService, WalletService walletService, ObjectMapper objectMapper) {
        this.paymentService = paymentService;
        this.walletService = walletService;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = {Topics.INVENTORY_EVENTS, Topics.ORDER_EVENTS, Topics.AUTH_EVENTS})
    public void onEvent(ConsumerRecord<String, String> record) {
        String eventType = EventRecords.eventType(record);
        switch (eventType) {
            case EventTypes.STOCK_RESERVED ->
                    paymentService.handleStockReserved(objectMapper.readValue(record.value(), STOCK_RESERVED));
            case EventTypes.ORDER_CANCELLED ->
                    paymentService.handleOrderCancelled(objectMapper.readValue(record.value(), ORDER_CANCELLED));
            case EventTypes.USER_REGISTERED ->
                    walletService.handleUserRegistered(objectMapper.readValue(record.value(), USER_REGISTERED));
            case null, default -> log.debug("Skipping {} from {} for order {}", eventType, record.topic(), record.key());
        }
    }
}
