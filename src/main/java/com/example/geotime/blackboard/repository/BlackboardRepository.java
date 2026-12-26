package com.example.geotime.blackboard.repository;

import com.example.geotime.blackboard.model.BlackboardState;
import java.util.Optional;
import java.util.function.UnaryOperator;

public interface BlackboardRepository {
    Optional<BlackboardState> findByUserAndSession(String userId, String sessionId);

    BlackboardState compareAndSwap(long expectedVersion, BlackboardState nextState);

    BlackboardState mergeSlotWithRetry(
            String userId,
            String sessionId,
            String agentName,
            String slotKey,
            Object slotValue,
            UnaryOperator<BlackboardState> statusTransition
    );
}
