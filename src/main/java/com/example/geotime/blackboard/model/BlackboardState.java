package com.example.geotime.blackboard.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record BlackboardState(
        String sessionId,
        String userId,
        long version,
        String status,
        String query,
        Map<String, Object> slots,
        List<String> contributors,
        Instant updatedAt
) {
    public static BlackboardState initial(String sessionId, String userId, String query) {
        return new BlackboardState(sessionId, userId, 1L, "OPEN", query, Map.of(), List.of(), Instant.now());
    }
}
