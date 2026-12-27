package dev.concord.gateway;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rate limit per caller (design D13): a token bucket per user id, or per client IP address for requests without a
 * token (sign-up, log-in, catalogue: that's what slows down password guessing). Over the limit → 429 with
 * {@code Retry-After: 1}, and the service is never called.
 *
 * <p>In memory, so each gateway instance counts separately (two instances = twice the allowance) and counts reset on
 * restart. Spring Cloud Gateway's built-in limiter shares counts through Redis; the project keeps Redis out of scope.
 * The IP is the TCP peer address; behind a load balancer it would have to come from a trusted X-Forwarded-For.
 */
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {

    private final ConcordGatewayProperties.RateLimit limit;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(ConcordGatewayProperties properties) {
        this.limit = properties.rateLimit();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return exchange.getPrincipal()
                .filter(JwtAuthenticationToken.class::isInstance)
                .map(p -> "user:" + ((JwtAuthenticationToken) p).getToken().getSubject())
                .defaultIfEmpty("ip:" + clientIp(exchange))
                .flatMap(key -> {
                    long now = System.nanoTime();
                    TokenBucket bucket = buckets.computeIfAbsent(key,
                            k -> new TokenBucket(limit.capacity(), limit.refillPerSecond(), now));
                    if (bucket.tryTake(now)) {
                        return chain.filter(exchange);
                    }
                    exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                    exchange.getResponse().getHeaders().set("Retry-After", "1");
                    return exchange.getResponse().setComplete();
                });
    }

    /** Keeps memory bounded: full buckets are dropped (a full bucket behaves exactly like a new one). */
    @Scheduled(fixedDelay = 60_000)
    void forgetIdleClients() {
        long now = System.nanoTime();
        buckets.values().removeIf(b -> b.isFull(now));
    }

    int trackedClients() {
        return buckets.size();
    }

    private static String clientIp(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote == null ? "unknown" : remote.getAddress().getHostAddress();
    }

    @Override
    public int getOrder() {
        return -1; // before the identity headers are set and before routing
    }
}
