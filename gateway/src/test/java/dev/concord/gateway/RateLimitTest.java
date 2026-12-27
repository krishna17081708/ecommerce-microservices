package dev.concord.gateway;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/** A tiny limit (3 at once, refill 1 per 10 s) so the 4th request in a row is refused. Separate class = own context. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "concord.gateway.rate-limit.capacity=3",
        "concord.gateway.rate-limit.refill-per-second=0.1"})
class RateLimitTest {

    static final FakeBackend backend;

    static {
        try {
            backend = new FakeBackend();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        for (String service : new String[]{"AUTH_URL", "ORDER_URL", "INVENTORY_URL", "PAYMENT_URL", "NOTIFICATION_URL"}) {
            registry.add(service, backend::url);
        }
    }

    @AfterAll
    static void stopBackend() throws Exception {
        backend.stop();
    }

    @Value("${local.server.port}")
    int port;
    @Autowired RateLimitFilter filter;

    @Test
    void fourthRequestInARow_is429_perUser_andTheServiceIsNotCalled() throws Exception {
        WebTestClient client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
        String alice = backend.token("user-a");
        for (int i = 0; i < 3; i++) {
            client.get().uri("/api/orders/x").header("Authorization", "Bearer " + alice).exchange()
                    .expectStatus().isOk();
        }
        client.get().uri("/api/orders/x").header("Authorization", "Bearer " + alice).exchange()
                .expectStatus().isEqualTo(429).expectHeader().valueEquals("Retry-After", "1");
        assertThat(backend.received).hasSize(3);

        // another user has their own bucket
        client.get().uri("/api/orders/x").header("Authorization", "Bearer " + backend.token("user-b")).exchange()
                .expectStatus().isOk();

        // without a token the bucket is per IP address: log-in attempts are limited too
        for (int i = 0; i < 3; i++) {
            client.post().uri("/api/auth/login").bodyValue("{}").exchange().expectStatus().isOk();
        }
        client.post().uri("/api/auth/login").bodyValue("{}").exchange().expectStatus().isEqualTo(429);
        assertThat(filter.trackedClients()).isEqualTo(3); // user-a, user-b, one IP
    }
}
