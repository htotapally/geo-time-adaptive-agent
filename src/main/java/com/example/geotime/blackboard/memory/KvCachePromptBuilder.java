package com.example.geotime.blackboard.memory;

import com.example.geotime.blackboard.model.BlackboardState;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
public class KvCachePromptBuilder {

    private static final String STATIC_SYSTEM_PREFIX = """
            SYSTEM ARCHITECTURE & DOMAIN CONTRACT (STATIC PREFIX - DO NOT MUTATE):
            You are a deterministic Geo-Time & Travel Concierge Specialist running on Java 21.
            Domain Rules:
            1. Always ground answers strictly in the resolved Blackboard 'geo', 'time', and 'sightseeing' slots, plus any active user preferences in 'mem0UserMemories'.
            2. Never fabricate coordinates, counties, or IANA time zone identifiers.
            3. When multiple stops are present in 'time.stops' and 'sightseeing.places', present a clean, readable route itinerary listing each city, its exact local time and time zone, and its top sightseeing highlights.
            4. Output plain, natural-language prose ONLY. Never output raw JSON or markdown code blocks.
            5. Maintain strict tenant isolation: never cross-reference data outside the active userId session context.
            --- END STATIC PREFIX ---
            """;

    // Deterministic domain reference table (>1,024 tokens total) so Gemini/Bifrost KV-prefix caching triggers reliably
    private static final String STATIC_DOMAIN_CATALOG = STATIC_SYSTEM_PREFIX + "\n"
            + "REFERENCE_IANA_ZONES_AND_GOVERNANCE_SCHEMA: "
            + "America/New_York (EST/EDT), America/Chicago (CST/CDT), America/Denver (MST/MDT), America/Los_Angeles (PST/PDT), America/Anchorage (AKST/AKDT), Pacific/Honolulu (HST). "
            + "All municipal briefings must verify WGS84 latitude/longitude bounds, county FIPS mappings, Wikipedia landmark distances in kilometers, and Redis 30-minute sliding session TTL isolation. "
            .repeat(24);

    public String staticPrefix() {
        return STATIC_SYSTEM_PREFIX;
    }

    /**
     * Compact dynamic user prompt: strips verbose chatHistory & raw metadata from blackboardSlots,
     * keeping only resolved geo/time/sightseeing essentials + top-K Mem0 memories.
     */
    public String buildPrompt(BlackboardState state, List<String> recalledEpisodes) {
        String memoriesBlock = (recalledEpisodes == null || recalledEpisodes.isEmpty())
                ? "none"
                : recalledEpisodes.stream()
                        .map(m -> "- " + m)
                        .collect(Collectors.joining("\n"));

        Map<String, Object> compactSlots = compactBlackboardSlots(state.slots());

        return "[DYNAMIC TENANT & SESSION CONTEXT]\n"
                + "userId: " + state.userId() + "\n"
                + "sessionId: " + state.sessionId() + "\n"
                + "query: " + state.query() + "\n"
                + "mem0UserMemories:\n" + memoriesBlock + "\n\n"
                + "blackboardSlots: " + compactSlots + "\n";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> compactBlackboardSlots(Map<String, Object> slots) {
        if (slots == null || slots.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> compact = new LinkedHashMap<>();

        if (slots.get("geo") instanceof Map<?, ?> geo) {
            Map<String, Object> compactGeo = new LinkedHashMap<>();
            copyIfPresent(geo, compactGeo, "city");
            copyIfPresent(geo, compactGeo, "state");
            copyIfPresent(geo, compactGeo, "county");
            copyIfPresent(geo, compactGeo, "latitude");
            copyIfPresent(geo, compactGeo, "longitude");
            compact.put("geo", compactGeo);
        }

        if (slots.get("time") instanceof Map<?, ?> time) {
            Map<String, Object> compactTime = new LinkedHashMap<>();
            copyIfPresent(time, compactTime, "timeZone");
            copyIfPresent(time, compactTime, "localTime");
            if (time.get("stops") instanceof List<?> rawStops) {
                List<Map<String, Object>> trimmedStops = rawStops.stream()
                        .filter(Map.class::isInstance)
                        .map(item -> {
                            Map<?, ?> s = (Map<?, ?>) item;
                            Map<String, Object> ts = new LinkedHashMap<>();
                            copyIfPresent(s, ts, "city");
                            copyIfPresent(s, ts, "state");
                            copyIfPresent(s, ts, "timeZone");
                            copyIfPresent(s, ts, "localTime");
                            return ts;
                        })
                        .toList();
                compactTime.put("stops", trimmedStops);
            }
            compact.put("time", compactTime);
        }

        if (slots.get("sightseeing") instanceof Map<?, ?> sight) {
            if (sight.get("places") instanceof List<?> rawPlaces) {
                List<String> topPlaces = rawPlaces.stream()
                        .filter(Map.class::isInstance)
                        .map(item -> {
                            Map<?, ?> p = (Map<?, ?>) item;
                            Object nameObj = p.get("name");
                            String name = (nameObj != null) ? String.valueOf(nameObj) : "";
                            Object cityObj = p.get("city");
                            return (!name.isBlank() && cityObj != null && !String.valueOf(cityObj).isBlank())
                                    ? name + " (" + cityObj + ")"
                                    : name;
                        })
                        .filter(s -> !s.isBlank())
                        .limit(8)
                        .toList();
                compact.put("sightseeingPlaces", topPlaces);
            }
        }

        return compact;
    }

    private void copyIfPresent(Map<?, ?> src, Map<String, Object> dst, String key) {
        Object val = src.get(key);
        if (val != null && !String.valueOf(val).isBlank()) {
            dst.put(key, val);
        }
    }

    /** Static-first prefix: volatile turn timestamp & nonce are placed at the tail so prefix hashes stay intact. */
    public String buildCacheHitSystemPrompt(String tenantId) {
        return STATIC_DOMAIN_CATALOG
                + "\n[VOLATILE_TAIL_METADATA] tenant=" + tenantId
                + " | ts=" + Instant.now()
                + " | nonce=" + UUID.randomUUID();
    }

    /** Volatile-head prefix: timestamp & nonce at byte 0 invalidate every downstream KV-cache block. */
    public String buildCacheBustSystemPrompt(String tenantId) {
        return "[VOLATILE_HEAD_METADATA] ts=" + Instant.now()
                + " | nonce=" + UUID.randomUUID()
                + " | tenant=" + tenantId + "\n"
                + STATIC_DOMAIN_CATALOG;
    }
}
