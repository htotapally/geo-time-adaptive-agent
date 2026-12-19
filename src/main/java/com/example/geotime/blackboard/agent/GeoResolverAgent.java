package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.tools.GeoTimeTools;
import com.example.geotime.model.LocationMatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class GeoResolverAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(GeoResolverAgent.class);
    public static final String EVENT_QUERY_RECEIVED = "GEO_TIME_QUERY_RECEIVED";
    public static final String EVENT_GEO_RESOLVED = "GEO_RESOLVED";

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;

    public GeoResolverAgent(
            GeoTimeTools geoTimeTools,
            BlackboardStateStore stateStore,
            RedisStreamBlackboardBus streamBus
    ) {
        this.geoTimeTools = geoTimeTools;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
    }

    @Override
    public String agentName() {
        return "GeoResolverAgent";
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return EVENT_QUERY_RECEIVED.equals(eventType);
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        String rawQuery = String.valueOf(event.payload().getOrDefault("query", "")).trim();
        String cityToken = extractCityToken(rawQuery);
        List<LocationMatch> matches = geoTimeTools.lookupLocation(cityToken);

        LocationMatch selected = matches.isEmpty()
                ? new LocationMatch(cityToken, "Unknown County", "Unknown State", 37.5407, -77.4360, false)
                : selectBestMatch(rawQuery, matches);

        Map<String, Object> geoSlot = Map.of(
                "city", selected.city(),
                "county", selected.county(),
                "state", selected.state(),
                "latitude", selected.latitude(),
                "longitude", selected.longitude(),
                "candidateCount", matches.size()
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "geo", geoSlot,
                s -> new com.example.geotime.blackboard.model.BlackboardState(
                        s.sessionId(), s.userId(), s.version(), "GEO_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt()
                )
        );

        log.info("[{}] Resolved '{}' -> {}, {} (session={})",
                agentName(), rawQuery, selected.city(), selected.state(), event.sessionId());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_GEO_RESOLVED,
                agentName(), event.traceparent(), geoSlot
        ));
    }

    private String extractCityToken(String query) {
        String cleaned = query.replaceAll("[?!.]", " ").replaceAll("\\s+", " ").trim();
        var matcher = java.util.regex.Pattern.compile(
                "(?i)\\b(?:in|to|visit|visiting|for|about)\\s+([A-Z][a-zA-Z]+(?:\\s+[A-Z][a-zA-Z]+)*)"
        ).matcher(cleaned);
        String candidate = null;
        while (matcher.find()) {
            candidate = matcher.group(1).trim();
        }
        if (candidate == null) {
            int commaIdx = cleaned.indexOf(',');
            candidate = (commaIdx > 0) ? cleaned.substring(0, commaIdx).trim() : cleaned;
        }
        return candidate;
    }

    private LocationMatch selectBestMatch(String rawQuery, List<LocationMatch> matches) {
        String lower = rawQuery.toLowerCase();
        return matches.stream()
                .filter(m -> lower.contains(m.state().toLowerCase()))
                .findFirst()
                .orElse(matches.getFirst());
    }
}
