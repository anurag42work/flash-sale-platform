package com.flashsale.catalog.inventory;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.UUID;

public final class InventoryDtos {

    private InventoryDtos() {
    }

    /** Reserve and release name the reservation: orderId + the product in the path (incident 015). */
    public record ReservationRequest(@NotNull UUID orderId, @NotNull @Min(1) @Max(1000) Integer quantity) {
    }

    /** unitPrice is read in the same transaction as the stock, so the order can snapshot it. */
    public record ReservationResponse(long productId, int quantity, BigDecimal unitPrice, int remaining) {
    }

    /** released = units given back by this call; 0 if there was nothing (left) to release. */
    public record ReleaseResponse(long productId, int released) {
    }
}
