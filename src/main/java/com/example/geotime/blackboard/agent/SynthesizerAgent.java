package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
        return TimeZoneAgent.EVENT_TIMEZONE_RESOLVED.equals(eventType)
                || SightseeingAgent.EVENT_SIGHTSEEING_RESOLVED.equals(eventType);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        BlackboardState current = stateStore.load(event.userId(), event.sessionId())
                .orElseThrow(() -> new IllegalStateException("Missing Blackboard state for session=" + event.sessionId()));

        if ("RESOLVED".equals(current.status())) {
            return;
        }
        // Barrier synchronization: wait until both parallel specialists (time + sightseeing) have populated their slots
        if (!current.slots().containsKey("time") || !current.slots().containsKey("sightseeing")) {
            return;
        }

        Map<String, Object> geo = (Map<String, Object>) current.slots().getOrDefault("geo", Map.of());
        Map<String, Object> time = (Map<String, Object>) current.slots().getOrDefault("time", Map.of());
        Map<String, Object> sight = (Map<String, Object>) current.slots().getOrDefault("sightseeing", Map.of());

        String city = String.valueOf(geo.getOrDefault("city", "Unknown City"));
        String state = String.valueOf(geo.getOrDefault("state", ""));
        String zone = String.valueOf(time.getOrDefault("timeZone", "UTC"));
        String localTime = String.valueOf(time.getOrDefault("localTime", ""));
        List<Map<String, String>> places = (List<Map<String, String>>) sight.getOrDefault("places", List.of());

        String landmarksSummary = places.isEmpty()
                ? "Historic Downtown"
                : places.stream().limit(4).map(p -> p.getOrDefault("name", "")).collect(Collectors.joining(", "));

        String answer = String.format(
                "In %s, %s (%s), the current local time is %s. Top nearby sightseeing highlights from our public landmark agent include: %s.",
                city, state, zone, localTime, landmarksSummary
        );

        Map<String, Object> synthesisSlot = Map.of(
                "answer", answer,
                "city", city,
                "state", state,
                "timeZone", zone,
                "localTime", localTime,
                "places", places
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "synthesis", synthesisSlot,
                s -> new BlackboardState(
                        s.sessionId(), s.userId(), s.version(), "RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt()
                )
        );

        log.info("[{}] Resolved multi-agent chat session={} -> {}", agentName(), event.sessionId(), answer);

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_BLACKBOARD_RESOLVED,
                agentName(), event.traceparent(), synthesisSlot
        ));
    }
}
