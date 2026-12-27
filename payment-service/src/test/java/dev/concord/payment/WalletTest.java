package dev.concord.payment;

import dev.concord.events.EventEnvelope;
import dev.concord.events.EventTypes;
import dev.concord.events.StockReserved;
import dev.concord.events.Topics;
import dev.concord.events.UserEventEnvelope;
import dev.concord.events.UserRegistered;
import dev.concord.payment.balance.CustomerBalance;
import dev.concord.payment.balance.CustomerBalanceRepository;
import dev.concord.payment.balance.WalletService;
import dev.concord.payment.payment.PaymentService;
import dev.concord.payment.payment.PaymentStatus;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M8.5: a wallet for every new sign-up. Real MySQL; the last test goes through real Kafka to prove the listener reads
 * {@code auth.events}.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "concord.outbox.scheduler-enabled=false",
        "concord.payment.welcome-wallet.balance=5000.00",
        "spring.datasource.password=unused-replaced-by-testcontainers"
})
class WalletTest {

    @Autowired WalletService walletService;
    @Autowired PaymentService paymentService;
    @Autowired CustomerBalanceRepository balances;
    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired ObjectMapper objectMapper;

    @Test
    void newUser_getsAWalletWithTheWelcomeBalance_andCanPayRightAway() {
        String user = "user-" + UUID.randomUUID();

        assertThat(walletService.handleUserRegistered(registered(user))).isTrue();

        CustomerBalance wallet = balances.findById(user).orElseThrow();
        assertThat(wallet.getBalance()).isEqualByComparingTo("5000.00");
        assertThat(wallet.getCurrency()).isEqualTo("INR");
        // the point of the feature: the first order of a new account is charged instead of failing UNKNOWN_CUSTOMER
        assertThat(paymentService.handleStockReserved(EventEnvelope.of(EventTypes.STOCK_RESERVED, UUID.randomUUID(),
                "m85", new StockReserved(user, new BigDecimal("1999.00"), "INR")))).isEqualTo(PaymentStatus.CHARGED);
        assertThat(balances.findById(user).orElseThrow().getBalance()).isEqualByComparingTo("3001.00");
    }

    @Test
    void sameEventTwice_opensOneWallet_andNeverTopsItUp() {
        String user = "user-" + UUID.randomUUID();
        UserEventEnvelope<UserRegistered> event = registered(user);
        walletService.handleUserRegistered(event);
        paymentService.handleStockReserved(EventEnvelope.of(EventTypes.STOCK_RESERVED, UUID.randomUUID(), "m85",
                new StockReserved(user, new BigDecimal("1000.00"), "INR")));

        assertThat(walletService.handleUserRegistered(event)).isFalse();             // redelivery: inbox skips it
        assertThat(walletService.handleUserRegistered(registered(user))).isFalse();  // new event id: INSERT IGNORE

        assertThat(balances.findById(user).orElseThrow().getBalance()).isEqualByComparingTo("4000.00");
    }

    @Test
    void existingWallet_isLeftAlone() {
        String user = "cust-" + UUID.randomUUID();
        balances.save(new CustomerBalance(user, new BigDecimal("12.34"), "INR")); // e.g. a seeded demo wallet

        assertThat(walletService.handleUserRegistered(registered(user))).isFalse();

        assertThat(balances.findById(user).orElseThrow().getBalance()).isEqualByComparingTo("12.34");
    }

    @Test
    void twoCopiesAtTheSameMoment_openExactlyOneWallet() throws Exception {
        for (int round = 0; round < 10; round++) {
            String user = "user-" + UUID.randomUUID();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<Boolean> open = () -> walletService.handleUserRegistered(registered(user));
                Future<Boolean> a = pool.submit(open);
                Future<Boolean> b = pool.submit(open);
                assertThat(a.get() ^ b.get()).as("exactly one of the two opened it").isTrue();
            } finally {
                pool.shutdown();
            }
            assertThat(balances.findById(user).orElseThrow().getBalance()).isEqualByComparingTo("5000.00");
        }
    }

    @Test
    void userRegisteredOnAuthEvents_opensTheWallet_throughKafka() throws Exception {
        String user = "user-" + UUID.randomUUID();
        UserEventEnvelope<UserRegistered> event = registered(user);
        ProducerRecord<String, String> record = new ProducerRecord<>(Topics.AUTH_EVENTS, user,
                objectMapper.writeValueAsString(event));
        record.headers().add(EventTypes.HEADER, EventTypes.USER_REGISTERED.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).get();

        long deadline = System.currentTimeMillis() + 30_000;
        while (balances.findById(user).isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        assertThat(balances.findById(user)).as("wallet opened from the Kafka event").isPresent();
        assertThat(balances.findById(user).orElseThrow().getBalance()).isEqualByComparingTo("5000.00");
    }

    private static UserEventEnvelope<UserRegistered> registered(String user) {
        return UserEventEnvelope.of(EventTypes.USER_REGISTERED, user, "m85-test", new UserRegistered(user));
    }
}
