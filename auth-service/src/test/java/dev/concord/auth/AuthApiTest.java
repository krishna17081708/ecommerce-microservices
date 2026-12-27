package dev.concord.auth;

import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "spring.datasource.password=unused-replaced-by-testcontainers",
        // the outbox rows are checked in the database; nothing is published (no Kafka in this test)
        "concord.outbox.scheduler-enabled=false"
})
class AuthApiTest {

    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void signUpThenLogIn_givesAnRs256TokenThatVerifiesWithThePublishedPublicKey() throws Exception {
        String email = unique("Ana") + "@Example.com";
        String userId = json.readTree(mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(body(email, "correct horse")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value(email.toLowerCase()))  // stored lower-case
                .andReturn().getResponse().getContentAsString()).get("userId").asString();

        JsonNode login = json.readTree(mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body(email.toUpperCase(), "correct horse")))   // email is case-insensitive
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(login.get("tokenType").asString()).isEqualTo("Bearer");
        assertThat(login.get("expiresIn").asLong()).isEqualTo(900);

        SignedJWT jwt = SignedJWT.parse(login.get("accessToken").asString());
        JWKSet jwks = JWKSet.parse(mvc.perform(get("/.well-known/jwks.json")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        RSAKey publicKey = (RSAKey) jwks.getKeyByKeyId(jwt.getHeader().getKeyID());
        assertThat(publicKey.isPrivate()).isFalse();                              // never the private half
        assertThat(jwt.getHeader().getAlgorithm().getName()).isEqualTo("RS256");
        assertThat(jwt.verify(new RSASSAVerifier(publicKey))).isTrue();
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo(userId);
        assertThat(claims.getIssuer()).isEqualTo("concord-auth");
        assertThat(claims.getStringClaim("role")).isEqualTo("CUSTOMER");
        assertThat(claims.getClaims()).doesNotContainKey("email");               // no personal data in the token
        assertThat(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime()).isEqualTo(900_000);
    }

    @Test
    void passwordIsStoredAsBcrypt_neverInPlainText() throws Exception {
        String email = unique("hash") + "@example.com";
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body(email, "plain-secret-1")))
                .andExpect(status().isCreated());
        String stored = jdbc.queryForObject("SELECT password_hash FROM users WHERE email = ?", String.class, email);
        assertThat(stored).startsWith("$2a$10$").doesNotContain("plain-secret-1");
    }

    @Test
    void sameEmailTwice_isAConflict_whateverTheCase() throws Exception {
        String email = unique("dup") + "@example.com";
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body(email, "password-1")))
                .andExpect(status().isCreated());
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(body(email.toUpperCase(), "password-2")))
                .andExpect(status().isConflict());
    }

    /** Unknown email and wrong password give the same answer, so the API can't be used to find out who has an account. */
    @Test
    void wrongPasswordAndUnknownEmail_lookTheSame() throws Exception {
        String email = unique("who") + "@example.com";
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body(email, "password-1")))
                .andExpect(status().isCreated());

        String wrongPassword = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body(email, "password-2")))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        String unknownEmail = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("nobody-" + email, "password-2")))
                .andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(wrongPassword).get("detail"))
                .isEqualTo(json.readTree(unknownEmail).get("detail"));
    }

    @Test
    void invalidSignUps_areRejected() throws Exception {
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("not-an-email", "password-1")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(body(unique("short") + "@example.com", "1234567")))
                .andExpect(status().isBadRequest());
        // 73 characters: BCrypt would silently ignore the end, so it is refused instead
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .content(body(unique("long") + "@example.com", "x".repeat(73))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void demoUsersLogInWithTheIdsOfTheDemoWallets() throws Exception {
        String token = json.readTree(mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("alice@concord.test", "concord-demo-123")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asString();
        assertThat(SignedJWT.parse(token).getJWTClaimsSet().getSubject()).isEqualTo("cust-alice");
    }

    @Test
    void theDemoAdmin_logsInWithTheAdminRole_andTheUserListHoldsNoEmailsOrHashes() throws Exception {
        String token = json.readTree(mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("admin@concord.test", "concord-demo-123")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .get("accessToken").asString();
        assertThat(SignedJWT.parse(token).getJWTClaimsSet().getStringClaim("role")).isEqualTo("ADMIN");

        String users = mvc.perform(get("/admin/users")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.userId == 'admin-ops')].role").value("ADMIN"))
                .andExpect(jsonPath("$[?(@.userId == 'cust-alice')].role").value("CUSTOMER"))
                .andReturn().getResponse().getContentAsString();
        assertThat(users).doesNotContain("@concord.test").doesNotContain("$2a$");
    }

    @Test
    void signUp_writesExactlyOneUserRegistered_inTheSameTransaction_keyedByTheUserId() throws Exception {
        String email = unique("wallet") + "@example.com";
        String userId = json.readTree(mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Correlation-Id", "m85-signup-1")
                        .content(body(email, "correct horse")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("userId").asString();

        var rows = jdbc.queryForList("SELECT topic, event_type, payload FROM outbox WHERE message_key = ?", userId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("topic")).isEqualTo("auth.events");
        assertThat(rows.get(0).get("event_type")).isEqualTo("UserRegistered");
        JsonNode event = json.readTree((String) rows.get(0).get("payload"));
        assertThat(event.get("userId").asString()).isEqualTo(userId);
        assertThat(event.get("payload").get("userId").asString()).isEqualTo(userId);
        assertThat(event.get("correlationId").asString()).isEqualTo("m85-signup-1");
        assertThat(event.has("orderId")).isFalse();                       // an account event, not an order event
        assertThat((String) rows.get(0).get("payload")).doesNotContain(email); // no personal data leaves Auth
    }

    @Test
    void failedSignUp_writesNoEvent() throws Exception {
        String email = unique("twice") + "@example.com";
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body(email, "password-1")))
                .andExpect(status().isCreated());
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM outbox", Long.class);

        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body(email, "password-2")))
                .andExpect(status().isConflict());
        mvc.perform(post("/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body("not-an-email", "password-1")))
                .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox", Long.class)).isEqualTo(before);
    }

    @Test
    void demoUsers_publishNoEvent_becauseTheirWalletsAreSeededInPayment() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE message_key IN ('cust-alice', 'cust-bob', "
                + "'cust-broke')", Long.class)).isZero();
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String body(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }
}
