package com.eventdriven.platform.inventory.reservation;

import com.eventdriven.platform.common.events.EventEnvelope;
import com.eventdriven.platform.common.events.order.OrderCreatedEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrderCreatedConsumerTest {

    private static final String ORDER_ID = "609c069d-bb28-4aa6-a6f3-7eaaf348a6f9";

    private static final String LEGACY_EVENT = """
            {
              "eventId": "evt-legacy",
              "eventType": "order.created",
              "occurredAt": "2026-05-18T10:00:00Z",
              "producer": "order-service",
              "aggregateId": "%s",
              "payload": {
                "orderId": "%s",
                "customerId": "9c271e8f-3ba0-4a2e-adf0-e5e53aa3cfb4",
                "totalAmount": 24.00,
                "currency": "USD",
                "items": [{
                  "productId": "480c3d1b-b1c2-459f-a673-25a437d7b763",
                  "sku": "CAT-001",
                  "productName": "Catalog item",
                  "quantity": 2,
                  "unitPrice": 12.00,
                  "lineTotal": 24.00
                }],
                "createdAt": "2026-05-18T10:00:00Z"
              }
            }
            """.formatted(ORDER_ID, ORDER_ID);

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final RecordingReservations reservations = new RecordingReservations();
    private final OrderCreatedConsumer consumer = new OrderCreatedConsumer(objectMapper, reservations);

    @Test
    void routesLegacyEventAndDefaultsMissingMetadata() throws Exception {
        EventEnvelope<OrderCreatedEvent> envelope = objectMapper.readValue(LEGACY_EVENT, new TypeReference<>() {});

        assertEquals(EventEnvelope.VERSION_1, envelope.schemaVersion());
        assertEquals(ORDER_ID, envelope.correlationId());

        consumer.handle(LEGACY_EVENT);
        assertEquals("evt-legacy", reservations.eventId);
        assertEquals(envelope.payload(), reservations.event);
    }

    @Test
    void routesVersionedOrderSnapshot() throws Exception {
        ObjectNode message = (ObjectNode) objectMapper.readTree(LEGACY_EVENT);
        message.put("eventId", "evt-versioned");
        message.put("schemaVersion", EventEnvelope.VERSION_1);
        message.put("correlationId", "checkout-1");
        message.put("additionalMetadata", "accepted");

        consumer.handle(message.toString());

        assertEquals("evt-versioned", reservations.eventId);
        assertEquals(UUID.fromString(ORDER_ID), reservations.event.orderId());
        assertEquals(new BigDecimal("24.00"), reservations.event.totalAmount().setScale(2));
        assertEquals(2, reservations.event.items().getFirst().quantity());
    }

    @Test
    void rejectsUnsupportedSchemaBeforeReservingStock() throws Exception {
        ObjectNode message = (ObjectNode) objectMapper.readTree(LEGACY_EVENT);
        message.put("schemaVersion", 2);

        assertThrows(IllegalArgumentException.class, () -> consumer.handle(message.toString()));
        assertNull(reservations.event);
    }

    private static final class RecordingReservations extends InventoryReservationService {

        private String eventId;
        private OrderCreatedEvent event;

        private RecordingReservations() {
            super(null, null, null);
        }

        @Override
        public void handleOrderCreated(String eventId, OrderCreatedEvent event) {
            this.eventId = eventId;
            this.event = event;
        }
    }
}
