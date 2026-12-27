package dev.concord.order.domain;

import dev.concord.events.OrderCancelled.CancelReason;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderStateMachineTest {

    private static Order newOrder() {
        return Order.place("cust-1", List.of(
                new OrderLine("p-1", "Blue T-shirt", new BigDecimal("999.00"), 2),
                new OrderLine("p-2", "Cap", new BigDecimal("1500.00"), 1)), "INR");
    }

    @Test
    void newOrderIsPendingWithTotalComputedFromLines() {
        Order order = newOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(order.getTotalAmount()).isEqualByComparingTo("3498.00");
    }

    @Test
    void pendingCanBeConfirmed() {
        Order order = newOrder();
        order.confirm();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void pendingCanBeCancelledWithReason() {
        Order order = newOrder();
        order.cancel(CancelReason.OUT_OF_STOCK);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order.getCancelReason()).isEqualTo(CancelReason.OUT_OF_STOCK);
    }

    @Test
    void confirmedOrderCannotBeCancelled() {
        Order order = newOrder();
        order.confirm();
        assertThatThrownBy(() -> order.cancel(CancelReason.TIMEOUT))
                .isInstanceOf(IllegalOrderTransitionException.class)
                .hasMessageContaining("CONFIRMED to CANCELLED");
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void cancelledOrderCannotBeConfirmed() {
        // the "late payment" case: the order stays CANCELLED; Payment refunds instead
        Order order = newOrder();
        order.cancel(CancelReason.TIMEOUT);
        assertThatThrownBy(order::confirm).isInstanceOf(IllegalOrderTransitionException.class);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void finalStatesAllowNoMoves() {
        assertThat(OrderStatus.CONFIRMED.isFinal()).isTrue();
        assertThat(OrderStatus.CANCELLED.isFinal()).isTrue();
        assertThat(OrderStatus.PENDING.isFinal()).isFalse();
        assertThat(OrderStatus.CONFIRMED.canMoveTo(OrderStatus.PENDING)).isFalse();
    }

    @Test
    void orderNeedsAtLeastOneLine() {
        assertThatThrownBy(() -> Order.place("cust-1", List.of(), "INR"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
