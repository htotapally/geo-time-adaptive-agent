package com.example.geotime.blackboard.memory;

import com.example.geotime.blackboard.agent.BlackboardAgent;
import com.example.geotime.blackboard.agent.SynthesizerAgent;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.Map;

@Component
public class EpisodicMemoryPromoter implements BlackboardAgent {

    private static final Logger log = LoggerFactory.getLogger(EpisodicMemoryPromoter.class);

    private final VectorStore vectorStore;
    private final BlackboardStateStore stateStore;

    public EpisodicMemoryPromoter(VectorStore vectorStore, BlackboardStateStore stateStore) {
        this.vectorStore = vectorStore;
        this.stateStore = stateStore;
    }

    @Override
    public String agentName() {
        return "EpisodicMemoryPromoter";
    }

    @Override
    public boolean supportsEventType(String eventType) {
        return SynthesizerAgent.EVENT_BLACKBOARD_RESOLVED.equals(eventType);
    }

    @Override
    public void onEvent(BlackboardEvent event) {
        String city = String.valueOf(event.payload().getOrDefault("city", ""));
        String state = String.valueOf(event.payload().getOrDefault("state", ""));
        String timeZone = String.valueOf(event.payload().getOrDefault("timeZone", ""));
        String answer = String.valueOf(event.payload().getOrDefault("answer", ""));

        String originalQuery = stateStore.load(event.userId(), event.sessionId())
                .map(s -> s.query())
                .orElse(city + ", " + state);

        String content = "Query: " + originalQuery + " | Resolved: " + city + ", " + state + " -> " + timeZone + " (" + answer + ")";
        Map<String, Object> metadata = Map.of(
                "userId", event.userId(),
                "sessionId", event.sessionId(),
                "city", city,
                "state", state,
                "timeZone", timeZone,
                "promotedAt", Instant.now().toString()
        );

        try {
            vectorStore.add(List.of(new Document(UUID.randomUUID().toString(), content, metadata)));
            log.info("[{}] Promoted session={} for userId={} to Milvus episodic memory",
                    agentName(), event.sessionId(), event.userId());
        } catch (Exception e) {
            log.warn("[{}] Non-blocking Milvus promotion warning for session={}: {}",
                    agentName(), event.sessionId(), e.getMessage());
        }
    }

    public List<Document> recallForUser(String userId, String query, int topK) {
        String safeUser = (userId == null || userId.isBlank()) ? "anonymous" : userId;
        SearchRequest req = SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThresholdAll()
                .filterExpression("userId == '" + safeUser.replace("'", "") + "'")
                .build();
        return vectorStore.similaritySearch(req);
    }
}
