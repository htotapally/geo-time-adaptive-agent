package com.example.geotime.blackboard.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record BlackboardEvent(
        String eventId,
        String sessionId,
        String userId,
        String type,
        String sourceAgent,
        String traceparent,
        Instant timestamp,
        Map<String, Object> payload
) {
    public static BlackboardEvent of(
            String sessionId, String userId, String type,
            String sourceAgent, String traceparent, Map<String, Object> payload
    ) {
        return new BlackboardEvent(
                UUID.randomUUID().toString(), sessionId,
                (userId == null || userId.isBlank()) ? "anonymous" : userId,
                type, sourceAgent, traceparent == null ? "" : traceparent,
                Instant.now(), payload == null ? Map.of() : Map.copyOf(payload)
        );
    }
}
