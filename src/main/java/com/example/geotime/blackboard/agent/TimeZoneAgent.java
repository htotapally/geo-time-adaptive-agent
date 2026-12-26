package com.example.geotime.blackboard.agent;

import com.aiops.context.blackboard.agent.BlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.example.geotime.tools.GeoTimeTools;
import com.example.geotime.tools.GeoTimeTools.TimeApiZoneResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class TimeZoneAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(TimeZoneAgent.class);
    public static final String EVENT_TIMEZONE_RESOLVED = "TIMEZONE_RESOLVED";
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z");

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;

    public TimeZoneAgent(GeoTimeTools geoTimeTools, BlackboardStateStore stateStore, RedisStreamBlackboardBus streamBus) {
        this.geoTimeTools = geoTimeTools;
        this.stateStore = stateStore;
        this.streamBus = streamBus;
    }

    @Override
    public String agentName() { return "TimeZoneAgent"; }

    @Override
    public boolean supportsEventType(String eventType) { return GeoResolverAgent.EVENT_GEO_RESOLVED.equals(eventType); }

    @Override
    @SuppressWarnings("unchecked")
    public void onEvent(BlackboardEvent event) {
        List<Map<String, Object>> cities = (List<Map<String, Object>>) event.payload().get("cities");
        if (cities == null || cities.isEmpty()) {
            cities = List.of(event.payload());
        }

        List<Map<String, String>> stopTimes = new ArrayList<>();
        for (Map<String, Object> c : cities) {
            String city = String.valueOf(c.getOrDefault("city", "Richmond"));
            String state = String.valueOf(c.getOrDefault("state", "Virginia"));
            String county = String.valueOf(c.getOrDefault("county", ""));
            double lat = ((Number) c.getOrDefault("latitude", 37.5407)).doubleValue();
            double lon = ((Number) c.getOrDefault("longitude", -77.4360)).doubleValue();

            TimeApiZoneResponse tz = geoTimeTools.getTimeZone(lat, lon, state, county);
            ZoneId zoneId = ZoneId.of((tz != null && tz.timeZone() != null) ? tz.timeZone() : "America/New_York");
            String localTime = ZonedDateTime.now(zoneId).format(DISPLAY_FMT);
            stopTimes.add(Map.of(
                    "city", city,
                    "state", state,
                    "timeZone", zoneId.getId(),
                    "localTime", localTime
            ));
        }

        Map<String, String> primary = stopTimes.getFirst();
        Map<String, Object> timeSlot = Map.of(
                "timeZone", primary.get("timeZone"),
                "localTime", primary.get("localTime"),
                "stops", stopTimes
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "time", timeSlot,
                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), "TIMEZONE_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt())
        );

        log.info("[{}] Resolved {} stop time(s) (session={})", agentName(), stopTimes.size(), event.sessionId());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_TIMEZONE_RESOLVED,
                agentName(), event.traceparent(), timeSlot
        ));
    }
}
