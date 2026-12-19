package com.example.geotime.blackboard.agent;

import com.example.geotime.blackboard.bus.RedisStreamBlackboardBus;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import com.example.geotime.tools.GeoTimeTools;
import com.example.geotime.tools.GeoTimeTools.TimeApiZoneResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

@Component
public class TimeZoneAgent implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(TimeZoneAgent.class);
    public static final String EVENT_TIMEZONE_RESOLVED = "TIMEZONE_RESOLVED";
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z");

    private final GeoTimeTools geoTimeTools;
    private final BlackboardStateStore stateStore;
    private final RedisStreamBlackboardBus streamBus;

    public TimeZoneAgent(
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
        return "TimeZoneAgent";
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return GeoResolverAgent.EVENT_GEO_RESOLVED.equals(eventType);
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        double lat = ((Number) event.payload().getOrDefault("latitude", 37.5407)).doubleValue();
        double lon = ((Number) event.payload().getOrDefault("longitude", -77.4360)).doubleValue();
        String state = String.valueOf(event.payload().getOrDefault("state", "Virginia"));
        String county = String.valueOf(event.payload().getOrDefault("county", "Richmond City"));

        TimeApiZoneResponse tz = geoTimeTools.getTimeZone(lat, lon, state, county);
        ZoneId zoneId = ZoneId.of((tz != null && tz.timeZone() != null) ? tz.timeZone() : "America/New_York");
        String localTime = ZonedDateTime.now(zoneId).format(DISPLAY_FMT);

        Map<String, Object> timeSlot = Map.of(
                "timeZone", zoneId.getId(),
                "localTime", localTime
        );

        stateStore.mergeSlotWithRetry(
                event.userId(), event.sessionId(), agentName(), "time", timeSlot,
                s -> new BlackboardState(
                        s.sessionId(), s.userId(), s.version(), "TIMEZONE_RESOLVED",
                        s.query(), s.slots(), s.contributors(), s.updatedAt()
                )
        );

        log.info("[{}] Resolved zone={} localTime={} (session={})",
                agentName(), zoneId.getId(), localTime, event.sessionId());

        streamBus.publish(BlackboardEvent.of(
                event.sessionId(), event.userId(), EVENT_TIMEZONE_RESOLVED,
                agentName(), event.traceparent(), timeSlot
        ));
    }
}
