package com.example.geotime.extraction;

import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.memory.Mem0MemoryService.ScoredMemory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@Component
@Order(3)
public class SpringAiRouteExtractor implements EntityExtractor<List<CityStop>> {

    private static final Logger log = LoggerFactory.getLogger(SpringAiRouteExtractor.class);

    private static final String ROUTE_PROMPT = """
            You are a U.S. geographic routing and entity-extraction assistant.
            Given the conversation history and current user message, output ONLY a JSON array of U.S. cities to look up.
            Format: [{"city":"<City Name>","state":"<Full U.S. State Name>"}]
            Rules:
            1. Single city query -> 1 object in the array. Set "state": "" (empty string) UNLESS the user explicitly named a state in the prompt or it is directly inherited from conversation/episodic history. Never guess a state for ambiguous cities like Springfield or Franklin.
            2. Road trip / "cities along the way" from Origin to Destination -> return 5 major highway stops in order from Origin to Destination (Origin, 3 intermediate major cities along the interstate route, Destination).
            3. Follow-up query like "what is the next city" or "same state" -> use the conversation history and prior stops to pick the next logical city along the route or in that state.
            4. Return ONLY the raw JSON array. No prose, no markdown backticks.
            """;

    private static final Pattern MUTATION_PATTERN =
            Pattern.compile("\\b(update|reroute|transfer|lock|mutate|change|migrate|set)\\b", Pattern.CASE_INSENSITIVE);

    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;

    public SpringAiRouteExtractor(
            @Autowired(required = false) ChatClient.Builder chatClientBuilder,
            ObjectMapper objectMapper
    ) {
        this.chatClient = (chatClientBuilder != null) ? chatClientBuilder.build() : null;
        this.objectMapper = objectMapper;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ExtractionResult<List<CityStop>> extract(
            String query,
            List<ScoredMemory> memories,
            Map<String, Object> currentSlots
    ) {
        String policyKey = MUTATION_PATTERN.matcher(query).find() ? "STRICT_MUTATION" : "DEFAULT_ADVISORY";
        if (chatClient == null) {
            return ExtractionResult.confident(
                    name(), List.of(new CityStop("Richmond", "Virginia")), 0.50, 0.40, 0.60, policyKey
            );
        }

        try {
            Map<String, Object> priorGeo = (Map<String, Object>) currentSlots.getOrDefault("priorGeo", currentSlots.get("geo"));
            List<Map<String, String>> chatHistory = (List<Map<String, String>>) currentSlots.getOrDefault("chatHistory", List.of());

            StringBuilder prompt = new StringBuilder();
            if (memories != null && !memories.isEmpty()) {
                prompt.append("User profile & location facts:\n");
                for (ScoredMemory hint : memories) {
                    prompt.append("- ").append(hint.memory()).append("\n");
                }
            }
            if (!chatHistory.isEmpty()) {
                int fromIdx = Math.max(0, chatHistory.size() - 2);
                prompt.append("Recent conversation (last 2 messages):\n");
                for (Map<String, String> t : chatHistory.subList(fromIdx, chatHistory.size())) {
                    String text = String.valueOf(t.getOrDefault("text", ""));
                    if ("assistant".equalsIgnoreCase(t.get("role")) && text.length() > 140) {
                        text = text.substring(0, 140) + "...";
                    }
                    prompt.append("- ").append(t.get("role")).append(": ").append(text).append("\n");
                }
            }
            if (priorGeo != null && priorGeo.get("cities") instanceof List<?> rawCities) {
                List<String> compactStops = rawCities.stream()
                        .filter(Map.class::isInstance)
                        .map(m -> ((Map<?, ?>) m).get("city") + ", " + ((Map<?, ?>) m).get("state"))
                        .toList();
                if (!compactStops.isEmpty()) {
                    prompt.append("Prior resolved stops: ").append(compactStops).append("\n");
                }
            }
            prompt.append("Current user query: ").append(query);

            var chatResponse = chatClient.prompt().system(ROUTE_PROMPT).user(prompt.toString()).call().chatResponse();
            String raw = (chatResponse != null && chatResponse.getResult() != null && chatResponse.getResult().getOutput() != null)
                    ? chatResponse.getResult().getOutput().getText()
                    : null;
            log.info("[{}] Raw LLM route response: {}", name(), raw);

            String cleaned = raw == null ? "" : raw.replaceAll("```json|```", "").trim();
            int s = cleaned.indexOf('['), e = cleaned.lastIndexOf(']');
            if (s >= 0 && e > s) {
                JsonNode arr = objectMapper.readTree(cleaned.substring(s, e + 1));
                List<CityStop> out = new ArrayList<>();
                for (JsonNode n : arr) {
                    String c = n.path("city").asText("").trim();
                    String st = n.path("state").asText("").trim();
                    if (!c.isBlank()) {
                        out.add(new CityStop(c, st));
                    }
                }
                if (!out.isEmpty()) {
                    return ExtractionResult.confident(name(), out, 0.86, 0.78, 0.92, policyKey);
                }
            }
        } catch (Exception ex) {
            log.warn("[{}] LLM route extraction fallback: {}", name(), ex.getMessage());
        }

        return ExtractionResult.confident(
                name(), List.of(new CityStop("Richmond", "Virginia")), 0.50, 0.40, 0.60, policyKey
        );
    }
}
