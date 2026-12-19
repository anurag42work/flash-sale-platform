package com.flashsale.catalog.inventory;

import java.util.UUID;

/** The reservation was already released or expired: a late reserve for it must not take stock (incident 015). */
public class ReservationClosedException extends RuntimeException {

    public ReservationClosedException(UUID orderId, long productId) {
        super("Reservation of product " + productId + " for order " + orderId + " is already released or expired");
    }
}
