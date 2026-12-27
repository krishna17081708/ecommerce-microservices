package dev.concord.payment.api;

import dev.concord.payment.balance.CustomerBalanceRepository;
import dev.concord.payment.payment.PaymentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;

/**
 * Read-only views for demos and tests: {@code GET /balances/{customerId}} and {@code GET /payments/{orderId}}.
 * No authentication yet (M7 puts the gateway in front).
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
