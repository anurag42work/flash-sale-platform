package com.flashsale.catalog.inventory;

import com.flashsale.catalog.inventory.InventoryDtos.ReleaseResponse;
import com.flashsale.catalog.inventory.InventoryDtos.ReservationRequest;
import com.flashsale.catalog.inventory.InventoryDtos.ReservationResponse;
import com.flashsale.catalog.product.ProductNotFoundException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal API for other services (order-service). The gateway has no route for /internal/**, so clients
 * cannot call it; only services on the internal network can.
 *
 * <p>Both calls can be repeated safely: they name the reservation (orderId + productId), see InventoryService.
 */
@RestController
@RequestMapping("/internal/inventory/{productId}")
class InventoryController {

    private final InventoryService inventory;
    private final MeterRegistry meters;

    InventoryController(InventoryService inventory, MeterRegistry meters) {
        this.inventory = inventory;
        this.meters = meters;
    }

    /**
     * stock_reserve_total{result}: reserved, out_of_stock, unknown_product or closed (the reserve came after its own
     * release, incident 015). Counted here, around the {@code @Transactional} service call, so "reserved" means the
     * transaction has committed. During a flash sale the out_of_stock share shows how fast the stock ran out.
     */
    @PostMapping("/reserve")
    ReservationResponse reserve(@PathVariable long productId, @Valid @RequestBody ReservationRequest request) {
        try {
            ReservationResponse reserved = inventory.reserve(request.orderId(), productId, request.quantity());
            countReserve("reserved");
            return reserved;
        } catch (OutOfStockException e) {
            countReserve("out_of_stock");
            throw e;
        } catch (ProductNotFoundException e) {
            countReserve("unknown_product");
            throw e;
        } catch (ReservationClosedException e) {
            countReserve("closed");
            throw e;
        }
    }

    @PostMapping("/release")
    ReleaseResponse release(@PathVariable long productId, @Valid @RequestBody ReservationRequest request) {
        return new ReleaseResponse(productId,
                inventory.release(request.orderId(), productId, request.quantity()));
    }

    private void countReserve(String result) {
        meters.counter("stock.reserve", "result", result).increment();
    }
}
