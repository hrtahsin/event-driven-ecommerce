package com.eventdriven.platform.order.orders;

import com.eventdriven.platform.order.orders.dto.OrderResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
class CheckoutReceiptRepository {

    private final JdbcClient jdbcClient;
    private final ObjectMapper objectMapper;

    CheckoutReceiptRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
        this.jdbcClient = jdbcClient;
        this.objectMapper = objectMapper;
    }

    Optional<Receipt> find(UUID customerId, String idempotencyKey) {
        return jdbcClient.sql("""
                        SELECT request_fingerprint, response
                        FROM checkout_receipts
                        WHERE customer_id = :customerId AND idempotency_key = :key
                        """)
                .param("customerId", customerId)
                .param("key", idempotencyKey)
                .query((row, rowNumber) -> new Receipt(row.getString("request_fingerprint"),
                        deserialize(row.getString("response"))))
                .optional();
    }

    boolean saveIfAbsent(String idempotencyKey, String fingerprint, OrderResponse response) {
        return jdbcClient.sql("""
                        INSERT INTO checkout_receipts (customer_id, idempotency_key, request_fingerprint, order_id, response)
                        VALUES (:customerId, :key, :fingerprint, :orderId, CAST(:response AS jsonb))
                        ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                        """)
                .param("customerId", response.customerId())
                .param("key", idempotencyKey)
                .param("fingerprint", fingerprint)
                .param("orderId", response.id())
                .param("response", serialize(response))
                .update() == 1;
    }

    private String serialize(OrderResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not store checkout response", exception);
        }
    }

    private OrderResponse deserialize(String response) {
        try {
            return objectMapper.readValue(response, OrderResponse.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not read checkout response", exception);
        }
    }

    record Receipt(String fingerprint, OrderResponse response) {
    }
}
