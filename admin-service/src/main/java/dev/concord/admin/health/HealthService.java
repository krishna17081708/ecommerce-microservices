package dev.concord.admin.health;

import dev.concord.admin.AdminProperties;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Asks every service for {@code /actuator/health}, all at once, each with a 1.5 s limit. This is what makes a crash
 * visible on the dashboard: a killed service turns DOWN on the next refresh.
 */
@Service
public class HealthService {

    public record ServiceHealth(String name, boolean up, String status, long latencyMs, String detail) {
    }

    private final AdminProperties properties;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(1000)).build();

    public HealthService(AdminProperties properties) {
        this.properties = properties;
    }

    public List<ServiceHealth> check() {
        List<CompletableFuture<ServiceHealth>> checks = new ArrayList<>();
        for (Map.Entry<String, String> s : properties.services().entrySet()) {
            checks.add(check(s.getKey(), s.getValue()));
        }
        checks.add(CompletableFuture.completedFuture(new ServiceHealth("admin", true, "UP", 0, "this service")));
        return checks.stream().map(CompletableFuture::join)
                .sorted(java.util.Comparator.comparingInt(h -> order(h.name()))).toList();
    }

    private CompletableFuture<ServiceHealth> check(String name, String url) {
        long started = System.nanoTime();
        HttpRequest request = HttpRequest.newBuilder(URI.create(url + "/actuator/health"))
                .timeout(Duration.ofMillis(1500)).GET().build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .handle((response, error) -> {
                    long ms = (System.nanoTime() - started) / 1_000_000;
                    if (error != null) {
                        return new ServiceHealth(name, false, "DOWN", ms, dev.concord.admin.overview.Section.describeError(error));
                    }
                    boolean up = response.statusCode() == 200 && response.body().contains("\"UP\"");
                    return new ServiceHealth(name, up, up ? "UP" : "DOWN", ms, "HTTP " + response.statusCode());
                });
    }

    private static int order(String name) {
        int i = List.of("gateway", "auth", "order", "inventory", "payment", "notification", "admin").indexOf(name);
        return i < 0 ? 99 : i;
    }
}
