package com.example.geotime.resolution;

import com.aiops.context.blackboard.agent.EvalFanoutBlackboardAgent;
import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.model.BlackboardEvent;
import com.aiops.context.blackboard.model.BlackboardState;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.config.AiopsContextProperties;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.extraction.ExtractionResult;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.resolution.CompositeEntity;
import com.aiops.context.resolution.CompositeEntityResolutionAgent;
import com.aiops.context.resolution.CompositeEntityResolutionAgent.ResolutionOutcome;
import com.aiops.context.resolution.FellegiSunterCandidateScorer;
import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import com.example.geotime.blackboard.agent.GeoResolverAgent;
import com.example.geotime.extraction.CityStop;
import com.example.geotime.extraction.DeterministicCodeExtractor;
import com.example.geotime.extraction.GeoToolsCatalogExtractor;
import com.example.geotime.extraction.SpringAiRouteExtractor;
import com.example.geotime.persistence.AgentCheckpointRepository;
import com.example.geotime.resolution.GeoRouteCore.ResolvedStop;
import com.example.geotime.tools.GeoTimeTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GeoResolutionComparisonTest {

    private static final Logger log = LoggerFactory.getLogger(GeoResolutionComparisonTest.class);
    private static final List<Map<String, Object>> COMPARISON_ROWS = new ArrayList<>();

    private static LettuceConnectionFactory redisFactory;
    private static BlackboardStateStore stateStore;
    private static RedisStreamBlackboardBus streamBus;
    private static Mem0MemoryService mem0MemoryService;
    private static SolrEntityIndexClient solrClient;
    private static GeoResolverAgent legacyAgent;
    private static CompositeEntityResolutionAgent<GeoRouteCore> pluginAgent;
    private static EvalFanoutBlackboardAgent evalFanoutAgent;

    @BeforeAll
    static void initLiveStack() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        redisFactory = new LettuceConnectionFactory("localhost", 6379);
        redisFactory.afterPropertiesSet();
        StringRedisTemplate redisTemplate = new StringRedisTemplate(redisFactory);
        stateStore = new BlackboardStateStore(redisTemplate, mapper);
        streamBus = new RedisStreamBlackboardBus(redisTemplate, mapper);

        GeoTimeTools realGeoTimeTools = new GeoTimeTools(
                RestClient.builder(), mock(AgentCheckpointRepository.class), mapper
        );

        AiopsContextProperties.Mem0 mem0Props = new AiopsContextProperties.Mem0();
        mem0Props.setEnabled(true);
        mem0Props.setBaseUrl(cfg("MEM0_URL", "http://localhost:8888"));
        mem0Props.setSearchLimit(5);
        mem0Props.setMinScore(Double.parseDouble(cfg("MEM0_MIN_SCORE", "0.25")));
        mem0Props.setUserOnlyWrites(true);
        mem0MemoryService = new Mem0MemoryService(mem0Props);

        OpenAiApi openAiApi = OpenAiApi.builder()
        		.baseUrl(cfg("BIFROST_HOST_URL", "http://localhost:18080"))
                .apiKey("CDOT_AI_SECRET_SECURE_TOKEN_2026_XYZ")
                .build();
        
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(openAiApi)
                .defaultOptions(OpenAiChatOptions.builder()
        		.model(cfg("PRIMARY_EXTRACTION_MODEL", "ollama/qwen2.5-coder:7b"))
                .temperature(0.1)
                .build())
                .build();
        
        ChatClient.Builder chatClientBuilder = ChatClient.builder(chatModel);

        List<EntityExtractor<List<CityStop>>> extractors = List.of(
                new DeterministicCodeExtractor(),
                new GeoToolsCatalogExtractor(realGeoTimeTools),
                new SpringAiRouteExtractor(chatClientBuilder, mapper)
        );

        legacyAgent = new GeoResolverAgent(
                realGeoTimeTools, stateStore, streamBus, mem0MemoryService, extractors
        );

        solrClient = new SolrEntityIndexClient(cfg("SOLR_URL", "http://localhost:8983"), "entity_resolution");        
        GeoRouteResolutionPlugin plugin = new GeoRouteResolutionPlugin();
        EntityExtractor<CompositeEntity<GeoRouteCore>> pluginExtractor =
                new GeoRouteEntityExtractorAdapter(extractors, realGeoTimeTools);

        pluginAgent = new CompositeEntityResolutionAgent<>(
                plugin,
                pluginExtractor,
                FellegiSunterCandidateScorer.withDefaultPriors(solrClient),
                stateStore,
                streamBus,
                new HitlPolicyFlyweightFactory(),
                mem0MemoryService,
                mapper,
                solrClient
        );

        evalFanoutAgent = new EvalFanoutBlackboardAgent(
                stateStore,
                streamBus,
                new HitlPolicyFlyweightFactory(),
                cfg("RAGAS_URL", "http://localhost:8101"),
                cfg("DEEPEVAL_URL", "http://localhost:8102")
        );
    }

    @AfterAll
    static void tearDownAndPrintScorecard() throws Exception {
        try {
            Path outDir = Path.of("target/eval-results");
            Files.createDirectories(outDir);
            Path jsonlPath = outDir.resolve("geo-resolution-comparison.jsonl");
            ObjectMapper mapper = new ObjectMapper();

            StringBuilder jsonlBuffer = new StringBuilder();
            StringBuilder table = new StringBuilder(
                    "\n==================== REAL PIPELINE A/B COMPARISON (ACCURACY + EVALS) ====================\n"
            );
            for (Map<String, Object> row : COMPARISON_ROWS) {
                jsonlBuffer.append(mapper.writeValueAsString(row)).append("\n");
                table.append(String.format(
                        "%-6s | Legacy: %-20s (%4dms, acc=%s, eval=%s)%n       | Plugin: %-20s (%4dms, acc=%s, eval=%s, hitl=%s)%n",
                        row.get("caseId"),
                        row.get("legacyStatus"), row.get("legacyLatencyMs"), row.get("legacyAccurate"), row.get("legacyEvalScores"),
                        row.get("pluginStatus"), row.get("pluginLatencyMs"), row.get("pluginAccurate"), row.get("pluginEvalScores"),
                        row.get("pluginHitl")
                ));
            }
            Files.writeString(jsonlPath, jsonlBuffer.toString(),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            table.append("=========================================================================================\n");
            log.info(table.toString());
        } finally {
            if (redisFactory != null) {
                redisFactory.destroy();
            }
        }
    }
    @Test
    @Order(1)
    @DisplayName("TC-01 [Real Tier-1 IATA Code]: Plugin resolves EWR cleanly vs. Legacy false disambiguation")
    void tc01_realDeterministicIataCodeParity() {
        String query = "Set my preferred international departure airport to EWR.";
        ComparisonResult res = runSideBySide(
                "TC-01", "cmp-user-1", query, true,
                List.of("IATA airport code EWR corresponds to Newark Liberty International Airport in Newark, New Jersey."),
                "Resolved geographic route: Newark, New Jersey",
                false
        );

        assertThat(res.legacyStatus()).isEqualTo("NEEDS_DISAMBIGUATION");
        assertThat(res.pluginStops()).containsExactly("Newark, New Jersey");
        assertThat(res.pluginHitl()).isFalse();
    }

    @Test
    @Order(2)
    @DisplayName("TC-02 [Real Tier-2 GeoTimeTools Catalog]: Richmond, Virginia lookup parity")
    void tc02_realCatalogLookupParity() {
        String query = "What time is it in Richmond, Virginia?";
        ComparisonResult res = runSideBySide(
                "TC-02", "cmp-user-2", query, false,
                List.of("Richmond, Virginia is the state capital of Virginia located at 37.5538, -77.4603."),
                "Resolved geographic route: Richmond, Virginia",
                true
        );

        assertThat(res.legacyStatus()).isEqualTo("GEO_RESOLVED");
        assertThat(res.legacyStops()).containsExactly("Richmond, Virginia");
        assertThat(res.pluginStops()).containsExactly("Richmond, Virginia");
    }

    @Test
    @Order(3)
    @DisplayName("TC-03 [Real Tier-3 Live Bifrost LLM]: Multi-stop road trip extraction (Richmond -> Austin)")
    void tc03_realBifrostLlmRouteExtraction() {
        String query = "Show me cities along the way on a road trip from Richmond, Virginia to Austin, Texas";
        ComparisonResult res = runSideBySide(
                "TC-03", "cmp-user-3", query, false,
                List.of("Interstate road trip itinerary starting in Richmond, Virginia and ending in Austin, Texas with 5 major waypoints."),
                "Resolved 5-stop road trip starting in Richmond, Virginia and ending in Austin, Texas.",
                true
        );

        assertThat(res.legacyStatus()).isEqualTo("GEO_RESOLVED");
        assertThat(res.legacyStops()).hasSize(5);
        assertThat(res.legacyStops().getFirst()).isEqualTo("Richmond, Virginia");
        assertThat(res.legacyStops().getLast()).isEqualTo("Austin, Texas");
        assertThat(res.pluginStops()).hasSize(5);
        assertThat(res.pluginStops().getFirst()).isEqualTo("Richmond, Virginia");
        assertThat(res.pluginStops().getLast()).isEqualTo("Austin, Texas");
        assertThat(res.pluginValidationErrors()).isEmpty();
    }

    @Test
    @Order(4)
    @DisplayName("TC-04 [Real Ambiguous Entity Gate]: 'Portland' triggers disambiguation / HITL pause")
    void tc04_realAmbiguousCityHitlGate() {
        String query = "Portland";
        ComparisonResult res = runSideBySide(
                "TC-04", "cmp-user-4", query, true,
                List.of("Portland is an ambiguous city name existing in both Oregon and Maine."),
                "AWAITING_HITL: Ambiguous location Portland requires human confirmation between Portland, Oregon and Portland, Maine.",
                true
        );

        assertThat(res.legacyStatus()).isEqualTo("NEEDS_DISAMBIGUATION");
        assertThat(res.pluginHitl()).isTrue();
        assertThat(res.pluginStatus()).isEqualTo("AWAITING_HITL");
    }

    @Test
    @Order(5)
    @DisplayName("TC-05 [Real Multi-Turn Non-Monotonic Revision]: Origin leg preserved on destination update")
    void tc05_realMultiTurnRouteRevision() {
        String userId = "cmp-user-5";
        String legacySession = "legacy-tc05-" + UUID.randomUUID();
        String pluginSession = "plugin-tc05-" + UUID.randomUUID();

        String turn1 = "Show me cities along the way on a road trip from Richmond, Virginia to Austin, Texas";
        stateStore.initialize(userId, legacySession, turn1);
        stateStore.initialize(userId, pluginSession, turn1);

        legacyAgent.onEvent(BlackboardEvent.of(
                legacySession, userId, GeoResolverAgent.EVENT_QUERY_RECEIVED,
                "TestIngress", "", Map.of("query", turn1)
        ));
        ResolutionOutcome<GeoRouteCore> turn1Outcome = pluginAgent.resolveTurn(
                stateStore.load(userId, pluginSession).orElseThrow(), "", false
        );
        String originalOrigin = turn1Outcome.entity().coreSchema().stops().getFirst().city()
                + ", " + turn1Outcome.entity().coreSchema().stops().getFirst().state();

        String turn2 = "Dallas, Texas";
        updateQuery(userId, legacySession, turn2);
        updateQuery(userId, pluginSession, turn2);

        long t0 = System.nanoTime();
        legacyAgent.onEvent(BlackboardEvent.of(
                legacySession, userId, GeoResolverAgent.EVENT_QUERY_RECEIVED,
                "TestIngress", "", Map.of("query", turn2)
        ));
        long legacyMs = (System.nanoTime() - t0) / 1_000_000L;

        long t1 = System.nanoTime();
        ResolutionOutcome<GeoRouteCore> turn2Outcome = pluginAgent.resolveTurn(
                stateStore.load(userId, pluginSession).orElseThrow(), "", false
        );
        long pluginMs = (System.nanoTime() - t1) / 1_000_000L;

        BlackboardState legacyFinal = stateStore.load(userId, legacySession).orElseThrow();
        List<String> legacyStops = extractLegacyStops(legacyFinal);
        List<String> pluginStops = turn2Outcome.entity().coreSchema().stops().stream()
                .map(s -> s.city() + ", " + s.state())
                .toList();

        List<String> contexts = List.of(
                "Turn 1 established a 5-stop road trip starting in Richmond, Virginia.",
                "Turn 2 updated the final destination stop to Dallas, Texas while keeping prior waypoints."
        );
        String groundTruth = "Resolved 5-stop geographic route starting in Richmond, Virginia and ending in Dallas, Texas.";

        Map<String, Double> legacyEval = evaluateOutcomeWithJudges(
                userId, legacySession, turn2, legacyFinal.status(), legacyStops, List.of(), contexts, groundTruth
        );
        
        Map<String, Double> pluginEval = evaluateOutcomeWithJudges(
                userId, pluginSession, turn2,
                stateStore.load(userId, pluginSession).orElseThrow().status(),
                pluginStops, turn2Outcome.validationErrors(), contexts, groundTruth
        );

        boolean legacyAccurate = legacyStops.size() == 5 && "Dallas, Texas".equals(legacyStops.getLast());
        boolean pluginAccurate = pluginStops.size() == 5
                && originalOrigin.equals(pluginStops.getFirst())
                && "Dallas, Texas".equals(pluginStops.getLast());

        recordRow("TC-05", turn2,
                legacyFinal.status(), legacyMs, legacyStops, legacyAccurate, legacyEval,
                stateStore.load(userId, pluginSession).orElseThrow().status(), pluginMs,
                pluginStops, pluginAccurate, pluginEval,
                turn2Outcome.hitlRequired(), turn2Outcome.validationErrors());

        assertThat(legacyStops).hasSizeLessThan(pluginStops.size());
        assertThat(pluginStops).hasSize(5);
        assertThat(pluginStops.getFirst()).isEqualTo(originalOrigin);
        assertThat(pluginStops.getLast()).isEqualTo("Dallas, Texas");
    }
    @Test
    @Order(6)
    @DisplayName("TC-06 [Real Mem0 Episodic Recall]: Disambiguates Springfield using live Mem0 (:8888)")
    void tc06_realMem0EpisodicMemoryDisambiguation() throws Exception {
        String userId = "cmp-mem0-" + UUID.randomUUID();
        mem0MemoryService.addConversationTurn(
                userId,
                "My family lives in Springfield, Illinois.",
                "Noted that your family lives in Springfield, Illinois."
        );
        Thread.sleep(3500);

        String query = "What is the local time in Springfield?";
        ComparisonResult res = runSideBySide(
                "TC-06", userId, query, false,
                List.of("User episodic memory states: My family lives in Springfield, Illinois."),
                "Resolved geographic route: Springfield, Illinois",
                true
        );

        assertThat(res.legacyStops()).containsExactly("Springfield, Illinois");
        assertThat(res.pluginStops()).containsExactly("Springfield, Illinois");
    }

    @Test
    @Order(7)
    @DisplayName("TC-07 [Real Neuro-Symbolic Invariant Gate]: Rejects 'Seattle to Seattle' before Blackboard commit")
    void tc07_realNeuroSymbolicInvariantRejection() {
        String query = "Book a flight from Seattle, Washington to Seattle, Washington";
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

        EntityExtractor<CompositeEntity<GeoRouteCore>> duplicateStopExtractor =
                (q, mem, slots) -> ExtractionResult.confident(
                        "DuplicateStopTestExtractor",
                        CompositeEntity.proposed(
                                GeoRouteResolutionPlugin.DOMAIN_TYPE,
                                new GeoRouteCore(
                                        List.of(
                                                new ResolvedStop("Seattle", "King County", "Washington", 47.6062, -122.3321),
                                                new ResolvedStop("Seattle", "King County", "Washington", 47.6062, -122.3321)
                                        ),
                                        "Seattle", "Washington", "DuplicateStopTestExtractor"
                                ),
                                List.of("query:" + q), 0.92, Instant.now(), Map.of()
                        ),
                        0.95, 0.92, 0.98, "DEFAULT_ADVISORY"
                );

        CompositeEntityResolutionAgent<GeoRouteCore> invariantTestAgent = new CompositeEntityResolutionAgent<>(
                new GeoRouteResolutionPlugin(),
                duplicateStopExtractor,
                FellegiSunterCandidateScorer.withDefaultPriors(solrClient),
                stateStore,
                streamBus,
                new HitlPolicyFlyweightFactory(),
                mem0MemoryService,
                mapper,
                solrClient
        );

        String pluginSession = "plugin-TC-07-" + UUID.randomUUID();
        stateStore.initialize("cmp-user-7", pluginSession, query);

        long t0 = System.nanoTime();
        ResolutionOutcome<GeoRouteCore> outcome = invariantTestAgent.resolveTurn(
                stateStore.load("cmp-user-7", pluginSession).orElseThrow(), "", true
        );
        long pluginMs = (System.nanoTime() - t0) / 1_000_000L;

        List<String> contexts = List.of("Route invariant rule: consecutive origin and destination stops cannot be identical.");
        String groundTruth = "VALIDATION_ERROR: Consecutive duplicate route stop detected: Seattle, Washington";

        Map<String, Double> pluginEval = evaluateOutcomeWithJudges(
                "cmp-user-7", pluginSession, query,
                stateStore.load("cmp-user-7", pluginSession).orElseThrow().status(),
                List.of(), outcome.validationErrors(), contexts, groundTruth
        );

        recordRow("TC-07", query,
                "N/A (No Invariant Gate)", 0L, List.of(), false, Map.of(),
                stateStore.load("cmp-user-7", pluginSession).orElseThrow().status(),
                pluginMs, List.of(), !outcome.validationErrors().isEmpty(), pluginEval,
                outcome.hitlRequired(), outcome.validationErrors());

        assertThat(outcome.validationErrors()).isNotEmpty();
        assertThat(outcome.validationErrors().getFirst()).contains("Consecutive duplicate route stop");
        assertThat(stateStore.load("cmp-user-7", pluginSession).orElseThrow().slots())
                .doesNotContainKey("entities:geo.route");
    }

    @Test
    @Order(8)
    @DisplayName("TC-08 [Real Apache Solr :8983]: Verifies entity indexing & Levenshtein ~1 fuzzy candidate scoring")
    void tc08_realSolrIndexingAndFuzzySearch() throws Exception {
        String query = "What time is it in Richmond, Virginia?";
        ComparisonResult res = runSideBySide(
                "TC-08", "cmp-solr-8", query, false,
                List.of("Richmond, Virginia is indexed in Apache Solr under domain_type_s=geo.route."),
                "Resolved geographic route: Richmond, Virginia",
                true
        );
        assertThat(res.pluginStops()).containsExactly("Richmond, Virginia");

        Thread.sleep(500);
        Map<String, Double> fuzzyScores = solrClient.searchCandidateScores(
                GeoRouteResolutionPlugin.DOMAIN_TYPE,
                null,
                Map.of("primaryCity", "ricmond"),
                List.of(),
                5
        );

        assertThat(fuzzyScores)
                .as("Solr (:8983) must return indexed Richmond entity on fuzzy query 'ricmond~1'")
                .isNotEmpty();
    }
    private ComparisonResult runSideBySide(
            String caseId,
            String userId,
            String query,
            boolean mutating,
            List<String> contexts,
            String groundTruth,
            boolean legacyExpectedValid
    ) {
        String legacySession = "legacy-" + caseId + "-" + UUID.randomUUID();
        String pluginSession = "plugin-" + caseId + "-" + UUID.randomUUID();

        stateStore.initialize(userId, legacySession, query);
        stateStore.initialize(userId, pluginSession, query);

        long t0 = System.nanoTime();
        legacyAgent.onEvent(BlackboardEvent.of(
                legacySession, userId, GeoResolverAgent.EVENT_QUERY_RECEIVED,
                "TestIngress", "", Map.of("query", query)
        ));
        long legacyMs = (System.nanoTime() - t0) / 1_000_000L;

        BlackboardState legacyState = stateStore.load(userId, legacySession).orElseThrow();
        List<String> legacyStops = extractLegacyStops(legacyState);

        long t1 = System.nanoTime();
        ResolutionOutcome<GeoRouteCore> outcome = pluginAgent.resolveTurn(
                stateStore.load(userId, pluginSession).orElseThrow(), "", mutating
        );
        long pluginMs = (System.nanoTime() - t1) / 1_000_000L;

        BlackboardState pluginState = stateStore.load(userId, pluginSession).orElseThrow();
        List<String> pluginStops = (outcome.entity() != null && outcome.validationErrors().isEmpty())
                ? outcome.entity().coreSchema().stops().stream().map(s -> s.city() + ", " + s.state()).toList()
                : List.of();

        Map<String, Double> legacyEval = evaluateOutcomeWithJudges(
                userId, legacySession, query, legacyState.status(), legacyStops, List.of(), contexts, groundTruth
        );
        Map<String, Double> pluginEval = evaluateOutcomeWithJudges(
                userId, pluginSession, query, pluginState.status(), pluginStops, outcome.validationErrors(), contexts, groundTruth
        );

        boolean legacyAccurate = (legacyExpectedValid && !legacyStops.isEmpty())
                || (!legacyExpectedValid && "NEEDS_DISAMBIGUATION".equals(legacyState.status()) && "TC-04".equals(caseId));
        boolean pluginAccurate = !pluginStops.isEmpty() && outcome.validationErrors().isEmpty();

        recordRow(caseId, query,
                legacyState.status(), legacyMs, legacyStops, legacyAccurate, legacyEval,
                pluginState.status(), pluginMs, pluginStops, pluginAccurate, pluginEval,
                outcome.hitlRequired(), outcome.validationErrors());

        return new ComparisonResult(
                legacyState.status(), legacyStops,
                pluginState.status(), pluginStops, outcome.hitlRequired(), outcome.validationErrors()
        );
    }

    private Map<String, Double> evaluateOutcomeWithJudges(
            String userId,
            String sessionId,
            String query,
            String status,
            List<String> resolvedStops,
            List<String> validationErrors,
            List<String> contexts,
            String groundTruth
    ) {
    	if (Boolean.parseBoolean(cfg("skipEvals", "false"))) {
            return Map.of();
        }
    	
        String synthesizedAnswer;
        if (validationErrors != null && !validationErrors.isEmpty()) {
            synthesizedAnswer = "VALIDATION_ERROR: " + String.join("; ", validationErrors);
        } else if ("AWAITING_HITL".equals(status) || "NEEDS_DISAMBIGUATION".equals(status)) {
            synthesizedAnswer = "AWAITING_HITL: Ambiguous location requires human confirmation. Candidates: " + resolvedStops;
        } else if (resolvedStops == null || resolvedStops.isEmpty()) {
            synthesizedAnswer = "No geographic locations resolved.";
        } else {
            synthesizedAnswer = "Resolved geographic route: " + String.join(" -> ", resolvedStops);
        }

        String traceId = UUID.randomUUID().toString();
        stateStore.mergeSlotWithRetry(userId, sessionId, "EvalHarness", "finalAnswer", synthesizedAnswer, s -> {
            Map<String, Object> slots = new LinkedHashMap<>(s.slots());
            slots.put("traceId", traceId);
            slots.put("finalAnswer", synthesizedAnswer);
            slots.put("retrievedMemories", contexts);
            if (groundTruth != null) {
                slots.put("groundTruth", groundTruth);
            }
            return new BlackboardState(s.sessionId(), s.userId(), s.version(), s.status(),
                    query, slots, s.contributors(), Instant.now());
        });

        evalFanoutAgent.onEvent(BlackboardEvent.of(
                sessionId, userId, "RESPONSE_COMMITTED", "EvalHarness", "", Map.of("traceId", traceId)
        ));

        BlackboardState scoredState = stateStore.load(userId, sessionId).orElseThrow();
        Object scorecardObj = scoredState.slots().get("evalScorecard");
        if (scorecardObj instanceof Map<?, ?> sc && sc.get("scores") instanceof Map<?, ?> scores) {
            Map<String, Double> result = new LinkedHashMap<>();
            scores.forEach((k, v) -> {
                if (v instanceof Number n) {
                    result.put(String.valueOf(k), Math.round(n.doubleValue() * 1000.0) / 1000.0);
                }
            });
            return result;
        }
        return Map.of();
    }
    private void updateQuery(String userId, String sessionId, String nextQuery) {
        stateStore.mergeSlotWithRetry(userId, sessionId, "TestIngress", "lastQuery", nextQuery,
                s -> new BlackboardState(s.sessionId(), s.userId(), s.version(), s.status(),
                        nextQuery, s.slots(), s.contributors(), Instant.now()));
    }

    @SuppressWarnings("unchecked")
    private List<String> extractLegacyStops(BlackboardState state) {
        Object geoObj = state.slots().get("geo");
        if (!(geoObj instanceof Map<?, ?> geoMap)) {
            return List.of();
        }
        Object citiesObj = geoMap.get("cities");
        if (!(citiesObj instanceof List<?> cities)) {
            return List.of();
        }
        return cities.stream()
                .filter(Map.class::isInstance)
                .map(m -> (Map<String, Object>) m)
                .map(m -> m.get("city") + ", " + m.get("state"))
                .toList();
    }

    private void recordRow(
            String caseId, String query,
            String legacyStatus, long legacyMs, List<String> legacyStops, boolean legacyAccurate, Map<String, Double> legacyEval,
            String pluginStatus, long pluginMs, List<String> pluginStops, boolean pluginAccurate, Map<String, Double> pluginEval,
            boolean pluginHitl, List<String> pluginErrors
    ) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("caseId", caseId);
        row.put("query", query);
        row.put("legacyStatus", legacyStatus);
        row.put("legacyLatencyMs", legacyMs);
        row.put("legacyStops", legacyStops);
        row.put("legacyAccurate", legacyAccurate);
        row.put("legacyEvalScores", legacyEval);
        row.put("pluginStatus", pluginStatus);
        row.put("pluginLatencyMs", pluginMs);
        row.put("pluginStops", pluginStops);
        row.put("pluginAccurate", pluginAccurate);
        row.put("pluginEvalScores", pluginEval);
        row.put("pluginHitl", pluginHitl);
        row.put("pluginValidationErrors", pluginErrors);
        COMPARISON_ROWS.add(row);
    }

    private record ComparisonResult(
            String legacyStatus,
            List<String> legacyStops,
            String pluginStatus,
            List<String> pluginStops,
            boolean pluginHitl,
            List<String> pluginValidationErrors
    ) {}
    
    private static String cfg(String key, String fallback) {
        String prop = System.getProperty(key);
        if (prop != null && !prop.isBlank()) return prop;
        String env = System.getenv(key);
        return (env != null && !env.isBlank()) ? env : fallback;
    }
    
}
