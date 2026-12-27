package dev.concord.gateway;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stands in for every service behind the gateway, and for the auth service's JWKS endpoint. It records what each
 * request looked like when it arrived (path and identity headers), so tests can see exactly what a service receives.
 */
final class FakeBackend {

    record Received(String method, String path, String customer, String role, String correlationId) {
    }

    final RSAKey authKey;
    final List<Received> received = new CopyOnWriteArrayList<>();
    private final HttpServer server;

    FakeBackend() throws Exception {
        authKey = new RSAKeyGenerator(2048).keyIDFromThumbprint(true).generate();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body;
            if (path.equals("/.well-known/jwks.json")) {
                body = new JWKSet(authKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            } else {
                var h = exchange.getRequestHeaders();
                received.add(new Received(exchange.getRequestMethod(), path, h.getFirst("X-Customer-Id"),
                        h.getFirst("X-User-Role"), h.getFirst("X-Correlation-Id")));
                body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    Received last() {
        return received.getLast();
    }

    /** A token as the auth service would issue it, signed with {@code key}. */
    static String token(RSAKey key, String subject, String issuer, Instant expiresAt) throws Exception {
        return token(key, subject, issuer, expiresAt, "CUSTOMER");
    }

    static String token(RSAKey key, String subject, String issuer, Instant expiresAt, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).subject(subject).claim("role", role)
                .issueTime(Date.from(expiresAt.minusSeconds(900))).expirationTime(Date.from(expiresAt))
                .jwtID(UUID.randomUUID().toString()).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
                .type(JOSEObjectType.JWT).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    String token(String subject) throws Exception {
        return token(authKey, subject, "concord-auth", Instant.now().plusSeconds(900));
    }

    /** M9: a token with role ADMIN. */
    String adminToken(String subject) throws Exception {
        return token(authKey, subject, "concord-auth", Instant.now().plusSeconds(900), "ADMIN");
    }

    void stop() throws IOException {
        server.stop(0);
    }
}
