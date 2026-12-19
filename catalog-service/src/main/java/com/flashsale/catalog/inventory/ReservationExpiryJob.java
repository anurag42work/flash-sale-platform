package com.flashsale.catalog.inventory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Gives back the stock of reservations that no order ever confirmed: order-service crashed between reserving and
 * saving, or its release call failed too (incident 015).
 *
 * <p>One short transaction per reservation (InventoryService.expireNext). Two instances can run this at the same time:
 * SKIP LOCKED gives each of them different rows, so no job lock is needed.
 */
@Component
class ReservationExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryJob.class);

    private final InventoryService inventory;
    private final ReservationProperties properties;

    ReservationExpiryJob(InventoryService inventory, ReservationProperties properties) {
        this.inventory = inventory;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${catalog.reservation.expiry-interval}",
            initialDelayString = "${catalog.reservation.expiry-interval}")
    void run() {
        int expired = 0;
        while (expired < properties.expiryBatch() && inventory.expireNext()) {
            expired++;
        }
        if (expired > 0) {
            log.warn("{} reservation(s) expired without an order, stock given back", expired);
        }
    }
}
