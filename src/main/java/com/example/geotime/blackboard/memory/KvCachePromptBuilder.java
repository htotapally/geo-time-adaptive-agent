package com.example.geotime.blackboard.memory;

import com.example.geotime.blackboard.model.BlackboardState;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.TreeMap;

@Component
public class KvCachePromptBuilder {

    // Static-first prefix: deterministic, zero timestamps/UUIDs so Gemini/Bifrost implicit KV cache hits at 95% discount
    private static final String STATIC_SYSTEM_PREFIX = """
            SYSTEM ARCHITECTURE & DOMAIN CONTRACT (STATIC PREFIX - DO NOT MUTATE):
            You are a deterministic Geo-Time Blackboard Synthesis Specialist running on Java 21.
            Domain Rules:
            1. Always ground answers strictly in the resolved Blackboard 'geo' and 'time' slots.
            2. Never fabricate coordinates, counties, or IANA time zone identifiers.
            3. Output concise, factual responses citing the resolved city, state, IANA time zone, and formatted local time.
            4. Maintain strict tenant isolation: never cross-reference data outside the active userId session context.
            Canonical Output Schema:
            {"city": "<string>", "state": "<string>", "timeZone": "<IANA-zone>", "localTime": "<YYYY-MM-DD HH:mm:ss z>", "summary": "<string>"}
            --- END STATIC PREFIX ---
            """;

    public String staticPrefix() {
        return STATIC_SYSTEM_PREFIX;
    }

    public String buildPrompt(BlackboardState state, List<String> recalledEpisodes) {
        // Sort slot keys deterministically to maximize prefix reuse across retries within the same session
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
