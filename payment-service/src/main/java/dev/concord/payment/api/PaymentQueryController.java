package dev.concord.payment.api;

import dev.concord.payment.balance.CustomerBalanceRepository;
import dev.concord.payment.payment.PaymentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;

/**
 * Read-only views: {@code GET /wallet} for the customer (through the gateway), and the internal
 * {@code GET /balances/{customerId}} and {@code GET /payments/{orderId}} for tests and admin (not routed by the gateway).
 */
@RestController
public class PaymentQueryController {

    private final CustomerBalanceRepository balances;
    private final PaymentRepository payments;

    public PaymentQueryController(CustomerBalanceRepository balances, PaymentRepository payments) {
        this.balances = balances;
        this.payments = payments;
    }

    public record BalanceResponse(String customerId, BigDecimal balance, String currency) {
    }

    public record PaymentResponse(String orderId, String paymentId, String customerId, BigDecimal amount,
                                  String currency, String status, String failureReason) {
    }

    /**
     * {@code GET /wallet}: the caller's own balance (M7). The customer comes from {@code X-Customer-Id}, which the
     * gateway sets from the verified token, so this is the only balance a customer can reach. The by-id endpoints
     * below are internal (tests, admin) and are not routed by the gateway.
     */
    @GetMapping("/wallet")
    public BalanceResponse wallet(@RequestHeader("X-Customer-Id") String customerId) {
        return balance(customerId);
    }

    @GetMapping("/balances/{customerId}")
    public BalanceResponse balance(@PathVariable String customerId) {
        return balances.findById(customerId)
                .map(b -> new BalanceResponse(b.getCustomerId(), b.getBalance(), b.getCurrency()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No balance for " + customerId));
    }

    @GetMapping("/payments/{orderId}")
    public PaymentResponse payment(@PathVariable String orderId) {
        return payments.findById(orderId)
                .map(p -> new PaymentResponse(p.getOrderId(), p.getPaymentId().toString(), p.getCustomerId(),
                        p.getAmount(), p.getCurrency(), p.getStatus().name(),
                        p.getFailureReason() == null ? null : p.getFailureReason().name()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No payment for " + orderId));
    }
}
