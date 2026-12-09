package com.eventdriven.platform.order.orders.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateOrderRequest(
        @NotEmpty
        @Size(max = CreateOrderRequest.MAX_LINES)
        List<@NotNull @Valid CreateOrderItemRequest> items
) {
    public static final int MAX_LINES = 50;
}
