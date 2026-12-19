package com.example.geotime.blackboard.memory;

import com.example.geotime.blackboard.model.BlackboardState;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.TreeMap;

@Component
public class KvCachePromptBuilder {

    private static final String STATIC_SYSTEM_PREFIX = """
            SYSTEM ARCHITECTURE & DOMAIN CONTRACT (STATIC PREFIX - DO NOT MUTATE):
            You are a deterministic Geo-Time & Travel Concierge Specialist running on Java 21.
            Domain Rules:
            1. Always ground answers strictly in the resolved Blackboard 'geo', 'time', and 'sightseeing' slots.
            2. Never fabricate coordinates, counties, or IANA time zone identifiers.
            3. When multiple stops are present in 'time.stops' and 'sightseeing.places', present a clean, readable route itinerary listing each city, its exact local time and time zone, and its top sightseeing highlights.
            4. Output plain, natural-language prose ONLY. Never output raw JSON or markdown code blocks.
            5. Maintain strict tenant isolation: never cross-reference data outside the active userId session context.
            --- END STATIC PREFIX ---
            """;

    public String staticPrefix() {
        return STATIC_SYSTEM_PREFIX;
    }

    public String buildPrompt(BlackboardState state, List<String> recalledEpisodes) {
        TreeMap<String, Object> sortedSlots = new TreeMap<>(state.slots());
        String episodesBlock = (recalledEpisodes == null || recalledEpisodes.isEmpty())
                ? "none"
                : String.join("\n- ", recalledEpisodes);

        return STATIC_SYSTEM_PREFIX
                + "\n[DYNAMIC TENANT & SESSION CONTEXT]\n"
                + "userId: " + state.userId() + "\n"
                + "sessionId: " + state.sessionId() + "\n"
                + "query: " + state.query() + "\n"
                + "recalledEpisodes:\n- " + episodesBlock + "\n"
                + "blackboardSlots: " + sortedSlots + "\n";
    }
}
