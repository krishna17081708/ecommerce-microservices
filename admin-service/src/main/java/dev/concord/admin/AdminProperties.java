package dev.concord.admin;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** See application.yml for what each setting means. */
@Validated
@ConfigurationProperties("concord.admin")
public record AdminProperties(
        @NotEmpty Map<String, String> services,
        @NotNull Duration stuckAfter,
        @NotNull Duration settleGrace,
        @NotNull Duration orderTimeout,
        @NotNull Demo demo) {

    public record Demo(@NotEmpty List<String> customers, @Min(1) @Max(200) int maxOrders) {
    }

    public String url(String service) {
        String url = services.get(service);
        if (url == null) {
            throw new IllegalArgumentException("no URL configured for " + service);
        }
        return url;
    }
}
