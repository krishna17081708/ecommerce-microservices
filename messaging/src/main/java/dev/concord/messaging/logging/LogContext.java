package dev.concord.messaging.logging;

import org.slf4j.MDC;

/**
 * Names of the logging context (SLF4J MDC) keys every service uses. The log pattern prints them on every line
 * ({@code logging.pattern.level} in application.yml), so one order can be followed across all services with a single
 * search for its correlation id.
 *
 * <p>MDC is per thread: whoever puts values in must remove them when the work is done, or the next task on that thread
 * (a pooled consumer or HTTP thread) would log with the wrong ids.
 */
public final class LogContext {

    public static final String CORRELATION_ID = "correlationId";
    public static final String ORDER_ID = "orderId";

    private LogContext() {
    }

    public static void set(String correlationId, String orderId) {
        put(CORRELATION_ID, correlationId);
        put(ORDER_ID, orderId);
    }

    public static void clear() {
        MDC.remove(CORRELATION_ID);
        MDC.remove(ORDER_ID);
    }

    private static void put(String key, String value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
