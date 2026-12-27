package dev.concord.inventory.api;

import dev.concord.inventory.reservation.ReservationRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** {@code GET /reservations/{orderId}}: what Inventory did for an order (for demos, tests and debugging). */
@RestController
public class ReservationController {

    private final ReservationRepository reservations;

    public ReservationController(ReservationRepository reservations) {
        this.reservations = reservations;
    }

    public record ReservationResponse(String orderId, String status, List<Item> items) {
        public record Item(String productId, int quantity) {
        }
    }

    @GetMapping("/reservations/{orderId}")
    public ReservationResponse get(@PathVariable String orderId) {
        return reservations.findById(orderId)
                .map(r -> new ReservationResponse(r.getOrderId(), r.getStatus().name(), r.getItems().stream()
                        .map(i -> new ReservationResponse.Item(i.getProductId(), i.getQuantity())).toList()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No reservation for " + orderId));
    }
}
