package com.example.geotime.temporal;

import com.example.geotime.blackboard.agent.GeoResolverAgent;
import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class BlackboardTemporalActivitiesImpl implements BlackboardTemporalActivities {

    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;

    public BlackboardTemporalActivitiesImpl(BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
    }

    @Override
    public BlackboardState initializeAndPublish(String userId, String sessionId, String query, String traceparent) {
        BlackboardState initial = stateStore.load(userId, sessionId)
                .orElseGet(() -> stateStore.initialize(userId, sessionId, query));

        streamBus.publish(BlackboardEvent.of(
                sessionId, userId, GeoResolverAgent.EVENT_QUERY_RECEIVED,
                "TemporalActivity", traceparent, Map.of("query", query)
        ));
        return initial;
    }

    @Override
    public BlackboardState loadBlackboardState(String userId, String sessionId) {
        return stateStore.load(userId, sessionId)
                .orElseThrow(() -> new IllegalStateException("Blackboard state missing for session=" + sessionId));
    }

    @Override
    public BlackboardState applyDisambiguationSelection(
            String userId, String sessionId, Map<String, Object> chosenLocation, String traceparent
    ) {
        BlackboardState updated = stateStore.mergeSlotWithRetry(
                userId, sessionId, "HumanReviewer", "geo", chosenLocation,
                s -> new BlackboardState(
                        s.sessionId(), s.userId(), s.version(), "GEO_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt()
                )
        );
        streamBus.publish(BlackboardEvent.of(
                sessionId, userId, GeoResolverAgent.EVENT_GEO_RESOLVED,
                "HumanReviewer", traceparent, chosenLocation
        ));
        return updated;
    }
}
