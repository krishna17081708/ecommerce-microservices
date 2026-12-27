package dev.concord.order.domain;

import java.util.Set;

/**
 * The order state machine (docs/design.md, section 4).
 *
 * <pre>
 * PENDING ──► CONFIRMED   (final)
 *    └──────► CANCELLED   (final)
 * </pre>
 *
 * The allowed moves live here, in one place, so no code path can invent a new one by accident.
 */
public enum OrderStatus {
    PENDING,
    CONFIRMED,
    CANCELLED;

    public Set<OrderStatus> allowedNext() {
        return switch (this) {
            case PENDING -> Set.of(CONFIRMED, CANCELLED);
            case CONFIRMED, CANCELLED -> Set.of();
        };
    }

    public boolean canMoveTo(OrderStatus next) {
        return allowedNext().contains(next);
    }

    public boolean isFinal() {
        return allowedNext().isEmpty();
    }
}
