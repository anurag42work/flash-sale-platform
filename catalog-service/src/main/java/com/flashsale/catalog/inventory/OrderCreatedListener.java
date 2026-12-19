package com.flashsale.catalog.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flashsale.common.event.EventEnvelope;
import com.flashsale.common.event.InvalidEventException;
import com.flashsale.common.event.OrderCreated;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Consumer group catalog-service on order.created: the order exists, so its reservations are confirmed and can no
 * longer expire (incident 015). payment-service reads the same topic in its own group.
 *
 * <p>No processed_events claim: confirming is a conditional status change, so a redelivered event changes nothing.
 * Acknowledged after the commit; errors go through config/KafkaErrorConfig (retries, then order.created.DLT).
 */
@Component
class OrderCreatedListener {

    private static final TypeReference<EventEnvelope<OrderCreated>> TYPE = new TypeReference<>() {
    };

    private final ObjectMapper json;
    private final InventoryService inventory;

    OrderCreatedListener(ObjectMapper json, InventoryService inventory) {
        this.json = json;
        this.inventory = inventory;
    }

    @KafkaListener(topics = OrderCreated.TOPIC)
    void onOrderCreated(ConsumerRecord<String, String> record, Acknowledgment ack) throws JsonProcessingException {
        OrderCreated order = json.readValue(record.value(), TYPE)
                .requireValid(OrderCreated.TYPE, OrderCreated.VERSION)
                .data();
        if (order.orderId() == null) {
            throw new InvalidEventException("orderId is missing");
        }
        inventory.confirm(order.orderId());
        ack.acknowledge();
    }
}
