package com.eventdriven.platform.common.events;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record EventEnvelope<T>(
        String eventId,
        String eventType,
        Instant occurredAt,
        String producer,
        String correlationId,
        String aggregateId,
        T payload,
        Integer schemaVersion
) {
    public static final int VERSION_1 = 1;

    public EventEnvelope {
        if (schemaVersion == null) {
            schemaVersion = VERSION_1;
        }
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = aggregateId;
        }
    }

    public EventEnvelope(String eventId, String eventType, Instant occurredAt, String producer,
                         String correlationId, String aggregateId, T payload) {
        this(eventId, eventType, occurredAt, producer, correlationId, aggregateId, payload, VERSION_1);
    }
}
