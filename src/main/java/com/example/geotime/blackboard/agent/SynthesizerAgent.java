package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class SynthesizerAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(SynthesizerAgent.class);
    public static final String EVENT_BLACKBOARD_RESOLVED = "BLACKBOARD_RESOLVED";

    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;

    public SynthesizerAgent(BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this.stateStore = stateStore;
        this.streamBus = streamBus;
    }

    @Override
    public String agentName() {
        return "SynthesizerAgent";
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return TimeZoneAgent.EVENT_TIMEZONE_RESOLVED.equals(eventType);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        BlackboardState current = stateStore.load(event.userId(), event.sessionId())
                .orElseThrow(() -> new IllegalStateException("Missing Blackboard state for session=" + event.sessionId()));

        Map<String, Object> geo = (Map<String, Object>) current.slots().getOrDefault("geo", Map.of());
        Map<String, Object> time = (Map<String, Object>) current.slots().getOrDefault("time", Map.of());

        String city = String.valueOf(geo.getOrDefault("city", "Unknown City"));
        String state = String.valueOf(geo.getOrDefault("state", ""));
        String zone = String.valueOf(time.getOrDefault("timeZone", "UTC"));
        String localTime = String.valueOf(time.getOrDefault("localTime", ""));

        String answer = String.format(
                "The current local time in %s, %s (%s) is %s.",
                city, state, zone, localTime
        );

        Map<String, Object> synthesisSlot = Map.of(
                "answer", answer,
                "city", city,
                "state", state,
                "timeZone", zone,
                "localTime", localTime
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "synthesis", synthesisSlot,
                s -> new BlackboardState(
                        s.sessionId(), s.userId(), s.version(), "RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt()
                )
        );

        log.info("[{}] Resolved Blackboard session={} -> {}", agentName(), event.sessionId(), answer);

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_BLACKBOARD_RESOLVED,
                agentName(), event.traceparent(), synthesisSlot
        ));
    }
}
