package com.eventdriven.platform.order.support;

public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException() {
        super("Idempotency-Key was already used for a different basket");
    }
}
