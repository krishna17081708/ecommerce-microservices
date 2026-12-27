package dev.concord.gateway;

import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The gateway with a fake backend: routing, the 401 wall, forged identity headers, token checks, correlation ids,
 * CORS. Every "backend saw" assertion is about what a real service would receive.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayTest {

    static final FakeBackend backend;

    static {
        try {
            backend = new FakeBackend();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void routesToTheFakeBackend(DynamicPropertyRegistry registry) {
        for (String service : new String[]{"AUTH_URL", "ORDER_URL", "INVENTORY_URL", "PAYMENT_URL", "NOTIFICATION_URL",
                "ADMIN_URL"}) {
            registry.add(service, backend::url);
        }
    }

    @AfterAll
    static void stopBackend() throws Exception {
        backend.stop();
    }

    @Value("${local.server.port}")
    int port;
    WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
        backend.received.clear();
    }

    @Test
    void noToken_is401_andNoServiceIsCalled() {
        client.get().uri("/api/orders/abc").exchange().expectStatus().isUnauthorized();
        client.post().uri("/api/orders").bodyValue("{}").exchange().expectStatus().isUnauthorized();
        client.get().uri("/api/wallet").exchange().expectStatus().isUnauthorized();
        client.get().uri("/api/notifications").exchange().expectStatus().isUnauthorized();
        assertThat(backend.received).isEmpty();
    }

    @Test
    void validToken_isRouted_andTheServiceGetsTheUserIdFromTheToken() throws Exception {
        client.get().uri("/api/orders/abc").header("Authorization", "Bearer " + backend.token("user-1"))
                .exchange().expectStatus().isOk();
        FakeBackend.Received r = backend.last();
        assertThat(r.path()).isEqualTo("/orders/abc"); // /api prefix stripped
        assertThat(r.customer()).isEqualTo("user-1");
        assertThat(r.role()).isEqualTo("CUSTOMER");
    }

    /** The point of the trust boundary: a client can't choose who it is. */
    @Test
    void forgedIdentityHeaders_areReplacedOrRemoved() throws Exception {
        client.get().uri("/api/orders/abc").header("Authorization", "Bearer " + backend.token("user-1"))
                .header("X-Customer-Id", "cust-alice").header("X-User-Role", "ADMIN")
                .exchange().expectStatus().isOk();
        assertThat(backend.last().customer()).isEqualTo("user-1");
        assertThat(backend.last().role()).isEqualTo("CUSTOMER");

        client.get().uri("/api/products").header("X-Customer-Id", "cust-alice").header("X-User-Role", "ADMIN")
                .exchange().expectStatus().isOk();                              // public route: no identity at all
        assertThat(backend.last().customer()).isNull();
        assertThat(backend.last().role()).isNull();
    }

    @Test
    void badTokens_are401() throws Exception {
        String expired = FakeBackend.token(backend.authKey, "user-1", "concord-auth", Instant.now().minusSeconds(120));
        String otherIssuer = FakeBackend.token(backend.authKey, "user-1", "someone-else", Instant.now().plusSeconds(900));
        String otherKey = FakeBackend.token(new RSAKeyGenerator(2048).keyIDFromThumbprint(true).generate(),
                "user-1", "concord-auth", Instant.now().plusSeconds(900));
        String good = backend.token("user-1");
        String[] parts = good.split("\\.");
        String tamperedPayload = parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"sub\":\"cust-alice\",\"iss\":\"concord-auth\",\"exp\":9999999999}".getBytes()) + "." + parts[2];
        String algNone = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes())
                + "." + parts[1] + ".";

        for (String token : new String[]{expired, otherIssuer, otherKey, tamperedPayload, algNone, "garbage"}) {
            client.get().uri("/api/orders/abc").header("Authorization", "Bearer " + token)
                    .exchange().expectStatus().isUnauthorized();
        }
        assertThat(backend.received).isEmpty();
    }

    @Test
    void publicRoutes_needNoToken() {
        client.get().uri("/api/products?ids=cap-black").exchange().expectStatus().isOk();
        assertThat(backend.last().path()).isEqualTo("/products");
        client.post().uri("/api/auth/login").bodyValue("{}").exchange().expectStatus().isOk();
        assertThat(backend.last().path()).isEqualTo("/auth/login");
        client.post().uri("/api/products").bodyValue("{}").exchange().expectStatus().isUnauthorized(); // GET only
    }

    /** M9: /api/admin/** needs role ADMIN. A customer's valid token is 403 and never reaches the admin service. */
    @Test
    void adminRoutes_needTheAdminRole() throws Exception {
        client.get().uri("/api/admin/overview").exchange().expectStatus().isUnauthorized();
        client.get().uri("/api/admin/overview").header("Authorization", "Bearer " + backend.token("cust-1"))
                .exchange().expectStatus().isForbidden();
        assertThat(backend.received).isEmpty();

        client.get().uri("/api/admin/overview").header("Authorization", "Bearer " + backend.adminToken("admin-ops"))
                .exchange().expectStatus().isOk();
        assertThat(backend.last().path()).isEqualTo("/admin/overview");
        assertThat(backend.last().role()).isEqualTo("ADMIN");
        assertThat(backend.last().customer()).isEqualTo("admin-ops");
    }

    /** Internal views are simply not routed: with a valid token they are 404, and no service is called. */
    @Test
    void internalEndpoints_areNotReachable() throws Exception {
        String token = backend.token("user-1");
        for (String path : new String[]{"/api/payments/x", "/api/balances/cust-alice", "/api/reservations/x",
                "/actuator/env", "/api/auth/whatever"}) {
            client.get().uri(path).header("Authorization", "Bearer " + token).exchange().expectStatus().isNotFound();
        }
        assertThat(backend.received).isEmpty();
    }

    @Test
    void correlationId_isCreatedOrKept_andReturned_evenOn401() throws Exception {
        String created = client.get().uri("/api/products").exchange().expectStatus().isOk()
                .returnResult(String.class).getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(created).matches("[0-9a-f-]{36}");
        assertThat(backend.last().correlationId()).isEqualTo(created);

        client.get().uri("/api/products").header("X-Correlation-Id", "demo-m7.1").exchange()
                .expectHeader().valueEquals("X-Correlation-Id", "demo-m7.1");
        assertThat(backend.last().correlationId()).isEqualTo("demo-m7.1");

        String unsafe = client.get().uri("/api/products").header("X-Correlation-Id", "bad id\twith tab").exchange()
                .returnResult(String.class).getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(unsafe).matches("[0-9a-f-]{36}");                            // replaced, never logged as given

        client.get().uri("/api/orders/abc").header("X-Correlation-Id", "on-401").exchange()
                .expectStatus().isUnauthorized().expectHeader().valueEquals("X-Correlation-Id", "on-401");
    }

    @Test
    void cors_allowsTheFrontendOrigin_only() {
        client.options().uri("/api/orders").header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Authorization, Content-Type")
                .exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "http://localhost:5173");
        client.options().uri("/api/orders").header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "POST")
                .exchange().expectStatus().isForbidden();
        assertThat(backend.received).isEmpty();
    }
}
