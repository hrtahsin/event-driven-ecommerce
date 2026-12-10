package com.eventdriven.platform.order.orders.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record CreateOrderItemRequest(
        @NotNull
        UUID productId,

        @NotNull
        @Min(1)
        @Max(CreateOrderItemRequest.MAX_QUANTITY)
        Integer quantity
) {
    public static final int MAX_QUANTITY = 1000;
}
