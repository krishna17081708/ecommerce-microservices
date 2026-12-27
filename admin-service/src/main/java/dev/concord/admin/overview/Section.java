package dev.concord.admin.overview;

import org.springframework.web.client.RestClientResponseException;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * One panel's data, or why it is missing. The dashboard must keep working while a service is down: Payment being
 * stopped makes the "money" parts say "unavailable", while orders, stock and health still refresh.
 */
public record Section<T>(T data, String error) {

    public static <T> Future<Section<T>> start(ExecutorService pool, Callable<T> call) {
        return pool.submit(() -> {
            try {
                return new Section<>(call.call(), null);
            } catch (RestClientResponseException e) {
                return new Section<>(null, "HTTP " + e.getStatusCode().value());
            } catch (Exception e) {
                return new Section<>(null, describeError(e));
            }
        });
    }

    public static <T> Section<T> join(Future<Section<T>> future) {
        try {
            return future.get();
        } catch (Exception e) {
            return new Section<>(null, describeError(e));
        }
    }

    public static String describeError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.web.client.RestClientResponseException http) {
                return "HTTP " + http.getStatusCode().value(); // the service answered, with an error
            }
        }
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        String name = root.getClass().getSimpleName();
        return switch (name) {
            // ClosedChannelException: how the JDK HTTP client reports a refused connection on Windows
            case "ConnectException", "ClosedChannelException", "HttpConnectTimeoutException" -> "service unreachable";
            case "HttpTimeoutException", "SocketTimeoutException" -> "service did not answer in time";
            default -> name + (root.getMessage() == null ? "" : ": " + root.getMessage());
        };
    }
}
