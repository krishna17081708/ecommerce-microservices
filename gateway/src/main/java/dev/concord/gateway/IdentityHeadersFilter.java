package dev.concord.gateway;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * The trust boundary (design D11). Services identify the caller by {@code X-Customer-Id} (D9). The gateway first
 * <b>removes</b> any {@code X-Customer-Id} / {@code X-User-Role} the client sent (otherwise anyone could claim to be
 * anyone), then sets them from the verified token: {@code sub} and the {@code role} claim. Requests to public routes
 * carry no identity at all.
 *
 * <p>This is only safe if the services can't be reached except through the gateway (network isolation); see the
 * design's "what does not work yet".
 */
@Component
public class IdentityHeadersFilter implements GlobalFilter, Ordered {

    public static final String CUSTOMER = "X-Customer-Id";
    public static final String ROLE = "X-User-Role";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return exchange.getPrincipal()
                .filter(JwtAuthenticationToken.class::isInstance)
                .cast(JwtAuthenticationToken.class)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(auth -> chain.filter(exchange.mutate().request(exchange.getRequest().mutate().headers(h -> {
                    h.remove(CUSTOMER);
                    h.remove(ROLE);
                    auth.ifPresent(a -> {
                        h.set(CUSTOMER, a.getToken().getSubject());
                        String role = a.getToken().getClaimAsString("role");
                        if (role != null) {
                            h.set(ROLE, role);
                        }
                    });
                }).build()).build()));
    }

    @Override
    public int getOrder() {
        return 0; // after rate limiting, before the routing filter (which runs last)
    }
}
