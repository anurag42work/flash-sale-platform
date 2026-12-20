package com.flashsale.order.catalog;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Calls catalog-service's internal inventory API. Every call has a connect and a read timeout: without them a
 * slow catalog would hold this request thread (and later a DB connection) forever.
 */
@Component
public class CatalogClient {

    private final RestClient rest;

    public CatalogClient(RestClient.Builder builder, CatalogProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        this.rest = builder.baseUrl(properties.baseUrl()).requestFactory(requestFactory).build();
    }

    public record Reservation(long productId, int quantity, BigDecimal unitPrice, int remaining) {
    }

    private record ReservationRequest(UUID orderId, int quantity) {
    }

    /**
     * Reserves stock under the name (orderId, productId), so it can be released without having seen the answer.
     *
     * @throws OutOfStockException         nothing was reserved
     * @throws UnknownProductException     nothing was reserved
     * @throws CatalogUnavailableException unknown outcome: the stock may be reserved, or still become reserved after
     *                                     this call gave up (incident 015). The caller must release it.
     */
    public Reservation reserve(UUID orderId, long productId, int quantity) {
        try {
            return rest.post()
                    .uri("/internal/inventory/{id}/reserve", productId)
                    .body(new ReservationRequest(orderId, quantity))
                    .retrieve()
                    .onStatus(status -> status.isSameCodeAs(HttpStatus.CONFLICT), (request, response) -> {
                        throw new OutOfStockException(productId);
                    })
                    .onStatus(status -> status.isSameCodeAs(HttpStatus.NOT_FOUND), (request, response) -> {
                        throw new UnknownProductException(productId);
                    })
                    .body(Reservation.class);
        } catch (RestClientException e) {
            // Connection refused, timeout, any other error status, or an answer that can't be read to its end (incident
            // 020: the timeout fires during the body). The parent class on purpose: that last case has no subclass.
            throw new CatalogUnavailableException(e);
        }
    }

    /** Safe to call whatever happened to the reserve, and more than once: catalog releases by reservation. */
    public void release(UUID orderId, long productId, int quantity) {
        try {
            rest.post()
                    .uri("/internal/inventory/{id}/release", productId)
                    .body(new ReservationRequest(orderId, quantity))
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException e) {
            throw new CatalogUnavailableException(e);
        }
    }
}
