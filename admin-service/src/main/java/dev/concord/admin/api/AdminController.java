package dev.concord.admin.api;

import dev.concord.admin.client.ServiceClient;
import dev.concord.admin.client.Views.OrderList;
import dev.concord.admin.consistency.ConsistencyService;
import dev.concord.admin.consistency.ConsistencyService.Report;
import dev.concord.admin.demo.DemoLoadService;
import dev.concord.admin.demo.DemoLoadService.DemoBatch;
import dev.concord.admin.overview.EventLogQueries;
import dev.concord.admin.overview.EventLogQueries.DeadLetter;
import dev.concord.admin.overview.OverviewService;
import dev.concord.admin.overview.OverviewService.Overview;
import dev.concord.admin.trace.TraceService;
import dev.concord.admin.trace.TraceService.Trace;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.Set;

/**
 * The admin API, reached as {@code /api/admin/**} through the gateway, which lets only ADMIN tokens through (M9).
 * Like every service it trusts the gateway's identity headers (D11) and does no token checks of its own.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);
    private static final Set<String> STATUSES = Set.of("PENDING", "CONFIRMED", "CANCELLED");

    private final OverviewService overview;
    private final ConsistencyService consistency;
    private final TraceService traces;
    private final DemoLoadService demo;
    private final EventLogQueries eventLog;
    private final ServiceClient services;

    public AdminController(OverviewService overview, ConsistencyService consistency, TraceService traces,
                           DemoLoadService demo, EventLogQueries eventLog, ServiceClient services) {
        this.overview = overview;
        this.consistency = consistency;
        this.traces = traces;
        this.demo = demo;
        this.eventLog = eventLog;
        this.services = services;
    }

    /** Everything the dashboard's first screen shows; refreshed by the page every 2 s. */
    @GetMapping("/overview")
    public Overview overview() {
        return overview.overview();
    }

    @GetMapping("/orders")
    public OrderList orders(@RequestParam(required = false) String status,
                            @RequestParam(defaultValue = "50") int limit) {
        if (status != null && !STATUSES.contains(status)) {
            throw new IllegalArgumentException("status must be one of " + STATUSES);
        }
        return services.orders(status, Math.clamp(limit, 1, 500));
    }

    @GetMapping("/orders/{orderId}/trace")
    public Trace trace(@PathVariable String orderId) {
        if (orderId.length() > 64) {
            throw new IllegalArgumentException("order id too long");
        }
        return traces.trace(orderId).orElseThrow(() -> new NotFound("No order or event with id " + orderId));
    }

    @GetMapping("/dead-letters")
    public List<DeadLetter> deadLetters(@RequestParam(defaultValue = "50") int limit) {
        return eventLog.deadLetters(Math.clamp(limit, 1, 500));
    }

    @GetMapping("/consistency")
    public Report consistency() {
        return consistency.check();
    }

    public record DemoRequest(@Min(1) @Max(200) int count) {
    }

    @PostMapping("/demo/orders")
    public DemoBatch demoOrders(@jakarta.validation.Valid @RequestBody DemoRequest request,
                                @RequestHeader(value = "X-Customer-Id", required = false) String admin) {
        log.info("Demo orders requested by {}: {}", admin, request.count());
        return demo.place(request.count());
    }

    // ---------------------------------------------------------------- errors (RFC 9457 problem details)

    static final class NotFound extends RuntimeException {
        NotFound(String message) {
            super(message);
        }
    }

    @ExceptionHandler(NotFound.class)
    ProblemDetail notFound(NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class})
    ProblemDetail badRequest(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /** A service the admin service needs right now is down: say which call failed, not a stack trace. */
    @ExceptionHandler({RestClientException.class, IllegalStateException.class})
    ProblemDetail upstream(RuntimeException e) {
        String detail = e instanceof RestClientResponseException r
                ? "A service answered HTTP " + r.getStatusCode().value()
                : "A service needed for this is unavailable: " + dev.concord.admin.overview.Section.describeError(e);
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, detail);
    }
}
