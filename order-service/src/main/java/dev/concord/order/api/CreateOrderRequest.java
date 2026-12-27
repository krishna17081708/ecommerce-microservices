package dev.concord.order.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/** Body of POST /orders. Only product ids and quantities: prices always come from Inventory. */
public record CreateOrderRequest(
        @NotEmpty @Size(max = 50) List<@Valid Item> items) {

    public record Item(
            @NotBlank @Size(max = 64) String productId,
            @Min(1) @Max(100) int quantity) {
    }
}
