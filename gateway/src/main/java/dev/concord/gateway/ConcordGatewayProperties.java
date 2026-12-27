package dev.concord.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** {@code concord.gateway.*}: named so it doesn't clash with Spring Cloud's own GatewayProperties. */
@ConfigurationProperties("concord.gateway")
public record ConcordGatewayProperties(Jwt jwt, Cors cors, RateLimit rateLimit) {

    public record Jwt(String jwkSetUri, String issuer) {
    }

    public record Cors(List<String> allowedOrigins) {
    }

    /** Token bucket: up to {@code capacity} requests at once, refilled at {@code refillPerSecond}. */
    public record RateLimit(int capacity, double refillPerSecond) {
    }
}
