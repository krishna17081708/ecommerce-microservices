package dev.concord.order.api;

import dev.concord.messaging.logging.LogContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Gives every HTTP request a correlation id: the client's {@code X-Correlation-Id} if it is safe, otherwise a new UUID.
 * The id goes into the logging context (so every log line of this request shows it), into a request attribute (the
 * controller copies it into {@code OrderCreated}), and back to the client in the response header.
 *
 * <p>"Safe" = 1–64 characters of letters, digits, {@code . _ -}. A client could otherwise send a huge value (too long
 * for {@code orders.correlation_id}) or characters that forge extra log lines. Until M7 the gateway doesn't exist,
 * so Order is the edge and must check this itself.
 */
@Component
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Correlation-Id";
    public static final String ATTRIBUTE = "concord.correlationId";
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader(HEADER);
        String correlationId = supplied != null && SAFE.matcher(supplied).matches()
                ? supplied : UUID.randomUUID().toString();
        request.setAttribute(ATTRIBUTE, correlationId);
        response.setHeader(HEADER, correlationId);
        LogContext.set(correlationId, null);
        try {
            chain.doFilter(request, response);
        } finally {
            LogContext.clear();
        }
    }
}
