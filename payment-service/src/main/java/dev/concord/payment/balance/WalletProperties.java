package dev.concord.payment.balance;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

/**
 * M8.5: the wallet Payment opens for every new sign-up. A simulated demo balance, so a fresh account can buy
 * something; a real shop would start at zero and add a top-up flow. Never negative (the table's CHECK agrees).
 */
@Validated
@ConfigurationProperties(prefix = "concord.payment.welcome-wallet")
public record WalletProperties(
        @NotNull @DecimalMin("0.00") BigDecimal balance,
        @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {
}
