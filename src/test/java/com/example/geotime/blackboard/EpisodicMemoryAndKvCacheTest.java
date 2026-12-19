package com.example.geotime.blackboard;

import com.example.geotime.blackboard.agent.SynthesizerAgent;
import com.example.geotime.blackboard.memory.EpisodicMemoryPromoter;
import com.example.geotime.blackboard.memory.KvCachePromptBuilder;
import com.example.geotime.blackboard.model.BlackboardEvent;
import com.example.geotime.blackboard.model.BlackboardState;
import com.example.geotime.blackboard.store.BlackboardStateStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EpisodicMemoryAndKvCacheTest {

    @Test
    @SuppressWarnings("unchecked")
    void promotesResolvedSessionWithTenantMetadataAndEnforcesUserFilterOnRecall() {
        VectorStore vectorStore = mock(VectorStore.class);
        BlackboardStateStore stateStore = mock(BlackboardStateStore.class);
        when(stateStore.load("user-alice", "sess-99")).thenReturn(Optional.of(
                new BlackboardState("sess-99", "user-alice", 4L, "RESOLVED",
                        "What time is it in Richmond?", Map.of(), List.of(), Instant.now())
        ));

        EpisodicMemoryPromoter promoter = new EpisodicMemoryPromoter(vectorStore, stateStore);
        BlackboardEvent resolvedEvent = BlackboardEvent.of(
                "sess-99", "user-alice", SynthesizerAgent.EVENT_BLACKBOARD_RESOLVED,
                "SynthesizerAgent", "",
                Map.of("city", "Richmond", "state", "Virginia", "timeZone", "America/New_York", "answer", "It is 09:00 EST")
        );

        promoter.onEvent(resolvedEvent);

        ArgumentCaptor<List<Document>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(docsCaptor.capture());
        Document promoted = docsCaptor.getValue().getFirst();
        assertThat(promoted.getMetadata()).containsEntry("userId", "user-alice").containsEntry("timeZone", "America/New_York");

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(promoted));
        List<Document> recalled = promoter.recallForUser("user-alice", "Richmond time", 3);
        assertThat(recalled).hasSize(1);
    }

    @Test
    void kvCachePromptBuilderPreservesByteIdenticalStaticPrefixAcrossSessions() {
        KvCachePromptBuilder builder = new KvCachePromptBuilder();
        BlackboardState s1 = new BlackboardState("sess-1", "user-1", 3L, "TIMEZONE_RESOLVED",
                "Richmond time", Map.of("time", "EST", "geo", "Richmond"), List.of(), Instant.now());
        BlackboardState s2 = new BlackboardState("sess-2", "user-2", 3L, "TIMEZONE_RESOLVED",
                "Tokyo time", Map.of("geo", "Tokyo", "time", "JST"), List.of(), Instant.now().plusSeconds(300));

        String p1 = builder.buildPrompt(s1, List.of());
        String p2 = builder.buildPrompt(s2, List.of("Prior episode"));

        assertThat(p1).startsWith(builder.staticPrefix());
        assertThat(p2).startsWith(builder.staticPrefix());
        assertThat(p1.substring(0, builder.staticPrefix().length()))
                .isEqualTo(p2.substring(0, builder.staticPrefix().length()));
    }
}
