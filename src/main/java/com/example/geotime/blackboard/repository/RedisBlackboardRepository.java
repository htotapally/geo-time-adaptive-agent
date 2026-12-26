package com.example.geotime.blackboard.repository;

import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.function.UnaryOperator;

@Repository
public class RedisBlackboardRepository implements BlackboardRepository {

    private final BlackboardStateStore store;

    public RedisBlackboardRepository(BlackboardStateStore store) {
        this.store = store;
    }

    @Override
    public Optional<BlackboardState> findByUserAndSession(String userId, String sessionId) {
        return store.load(userId, sessionId);
    }

    @Override
    public BlackboardState compareAndSwap(long expectedVersion, BlackboardState nextState) {
        return store.compareAndSwap(expectedVersion, nextState);
    }

    @Override
    public BlackboardState mergeSlotWithRetry(
            String userId,
            String sessionId,
            String agentName,
            String slotKey,
            Object slotValue,
            UnaryOperator<BlackboardState> statusTransition
    ) {
        return store.mergeSlotWithRetry(userId, sessionId, agentName, slotKey, slotValue, statusTransition);
    }
}
