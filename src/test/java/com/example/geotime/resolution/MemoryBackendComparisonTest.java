package com.example.geotime.resolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.client.RestClient;

import com.aiops.context.blackboard.bus.RedisStreamBlackboardBus;
import com.aiops.context.blackboard.store.BlackboardStateStore;
import com.aiops.context.config.AiopsContextProperties;
import com.aiops.context.extraction.EntityExtractor;
import com.aiops.context.hitl.HitlPolicyFlyweightFactory;
import com.aiops.context.memory.GraphitiMemoryService;
import com.aiops.context.memory.LongTermMemoryStore;
import com.aiops.context.memory.Mem0MemoryService;
import com.aiops.context.resolution.CompositeEntity;
import com.aiops.context.resolution.CompositeEntityResolutionAgent;
import com.aiops.context.resolution.CompositeEntityResolutionAgent.ResolutionOutcome;
import com.aiops.context.resolution.FellegiSunterCandidateScorer;
import com.aiops.context.resolution.solr.SolrEntityIndexClient;
import com.example.geotime.extraction.CityStop;
import com.example.geotime.extraction.DeterministicCodeExtractor;
import com.example.geotime.extraction.GeoToolsCatalogExtractor;
import com.example.geotime.extraction.SpringAiRouteExtractor;
import com.example.geotime.persistence.AgentCheckpointRepository;
import com.example.geotime.tools.GeoTimeTools;
import com.fasterxml.jackson.databind.ObjectMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MemoryBackendComparisonTest {

    private static final Logger log = LoggerFactory.getLogger(MemoryBackendComparisonTest.class);
    private static final Map<String, String> DOT_ENV = loadDotEnv();

    private BlackboardStateStore stateStore;
    private RedisStreamBlackboardBus streamBus;
    private SolrEntityIndexClient solrClient;
    private GeoRouteResolutionPlugin plugin;
    private EntityExtractor<CompositeEntity<GeoRouteCore>> pluginExtractor;
    private ObjectMapper mapper;
    private LongTermMemoryStore longTermMemoryStore;
    private GraphitiMemoryService graphitiStore;

    private record BackendRun(
            String backend,
            String status,
            long ingestMs,
            long resolveMs,
            List<String> retrievedMemories,
            List<String> resolvedStops,
            boolean accurate
    ) {}

    private record MemoryCaseResult(String caseId, String scenario, BackendRun mem0, BackendRun graphiti) {}

    private final List<MemoryCaseResult> summary = new ArrayList<>();

    private static Map<String, String> loadDotEnv() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Path candidate : List.of(Path.of(".env"), Path.of("../.env"))) {
            if (Files.isRegularFile(candidate)) {
                try {
                    for (String line : Files.readAllLines(candidate)) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                            int eq = trimmed.indexOf('=');
                            map.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
                        }
                    }
                    break;
                } catch (Exception ignored) {}
            }
        }
        return map;
    }

    private static String cfg(String key, String fallback) {
        String prop = System.getProperty(key);
        if (prop != null && !prop.isBlank()) return prop;
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env;
        return DOT_ENV.getOrDefault(key, fallback);
    }

    @BeforeAll
    void initLiveStack() {
        this.mapper = new ObjectMapper().findAndRegisterModules();

        RedisStandaloneConfiguration redisCfg = new RedisStandaloneConfiguration(
                cfg("REDIS_HOST", "localhost"),
                Integer.parseInt(cfg("REDIS_PORT", "6379"))
        );
        LettuceConnectionFactory factory = new LettuceConnectionFactory(redisCfg);
        factory.afterPropertiesSet();
        StringRedisTemplate redisTemplate = new StringRedisTemplate(factory);

        stateStore = new BlackboardStateStore(redisTemplate, mapper);
        streamBus = new RedisStreamBlackboardBus(redisTemplate, mapper);
        solrClient = new SolrEntityIndexClient(cfg("SOLR_URL", "http://localhost:8983"), "entity_resolution");

        OpenAiApi openAiApi = OpenAiApi.builder()
                .baseUrl(cfg("BIFROST_HOST_URL", "http://localhost:18080"))
                .apiKey(cfg("BIFROST_API_KEY", "bifrost-local"))
                .build();
        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(openAiApi)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(cfg("PRIMARY_EXTRACTION_MODEL", "ollama/qwen2.5-coder:7b"))
                        .temperature(0.1)
                        .build())
                .build();

        GeoTimeTools geoTimeTools = new GeoTimeTools(
                RestClient.builder(),
                mock(AgentCheckpointRepository.class),
                mapper
        );
        ChatClient.Builder chatClientBuilder = ChatClient.builder(chatModel);

        List<EntityExtractor<List<CityStop>>> extractors = List.of(
                new DeterministicCodeExtractor(),
                new GeoToolsCatalogExtractor(geoTimeTools),
                new SpringAiRouteExtractor(chatClientBuilder, mapper)
        );
        plugin = new GeoRouteResolutionPlugin();
        pluginExtractor = new GeoRouteEntityExtractorAdapter(extractors, geoTimeTools);

        AiopsContextProperties.Mem0 mem0Props = new AiopsContextProperties.Mem0();
        mem0Props.setEnabled(true);
        mem0Props.setBaseUrl(cfg("MEM0_BASE_URL", "http://localhost:8888"));
        mem0Props.setSearchLimit(5);
        mem0Props.setMinScore(Double.parseDouble(cfg("MEM0_MIN_SCORE", "0.25")));
        mem0Props.setUserOnlyWrites(true);
        longTermMemoryStore = new Mem0MemoryService(mem0Props);

        graphitiStore = new GraphitiMemoryService(
                cfg("GRAPHITI_URL", "http://localhost:8005"),
                5,
                true
        );
    }
    
    @Test
    @Order(1)
    void mb01_singleHopCityDisambiguation() {
        List<String> turns = List.of("My family lives in Springfield, Illinois.");
        String query = "What is the local time in Springfield?";
        List<String> expected = List.of("Springfield, Illinois");

        BackendRun mem0Run = runPipeline("Mem0", longTermMemoryStore, turns, query, expected);
        BackendRun graphitiRun = runPipeline("Graphiti", graphitiStore, turns, query, expected);
        summary.add(new MemoryCaseResult("MB-01", "Single-hop disambiguation (Springfield, IL)", mem0Run, graphitiRun));

        assertThat(graphitiRun.retrievedMemories()).anyMatch(m -> m.toLowerCase().contains("illinois"));
    }

    @Test
    @Order(2)
    void mb02_biTemporalPreferenceInvalidation() {
        List<String> turns = List.of(
                "My primary cold-chain distribution hub is Newark, New Jersey.",
                "Effective today, we relocated our primary cold-chain distribution hub from Newark, New Jersey to Austin, Texas."
        );
        String query = "Check local time at my primary cold-chain distribution hub.";
        List<String> expected = List.of("Austin, Texas");

        BackendRun mem0Run = runPipeline("Mem0", longTermMemoryStore, turns, query, expected);
        BackendRun graphitiRun = runPipeline("Graphiti", graphitiStore, turns, query, expected);
        summary.add(new MemoryCaseResult("MB-02", "Bi-temporal hub revision (Newark -> Austin)", mem0Run, graphitiRun));

        assertThat(graphitiRun.retrievedMemories()).anyMatch(m -> m.toLowerCase().contains("austin"));
    }

    @Test
    @Order(3)
    void mb03_twoHopRelationalTraversal() {
        List<String> turns = List.of(
                "Shipment SHP-8841 is assigned to Carrier Apex.",
                "Carrier Apex routes all Midwest cold-chain freight through Louisville, Kentucky."
        );
        String query = "What is the local time at the hub handling shipment SHP-8841?";
        List<String> expected = List.of("Louisville, Kentucky");

        BackendRun mem0Run = runPipeline("Mem0", longTermMemoryStore, turns, query, expected);
        BackendRun graphitiRun = runPipeline("Graphiti", graphitiStore, turns, query, expected);
        summary.add(new MemoryCaseResult("MB-03", "2-hop traversal (SHP-8841 -> Apex -> Louisville)", mem0Run, graphitiRun));

        assertThat(graphitiRun.retrievedMemories()).anyMatch(m -> m.toLowerCase().contains("louisville"));
    }

    @Test
    @Order(4)
    void mb04_concurrentMultiTenantIsolation() throws Exception {
        String tenantA = "tenantA-" + UUID.randomUUID();
        String tenantB = "tenantB-" + UUID.randomUUID();

        graphitiStore.addConversationTurn(tenantA, "My regional depot is Richmond, Virginia.", "");
        graphitiStore.addConversationTurn(tenantB, "My regional depot is Richmond, California.", "");

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futA = executor.submit(() -> resolveSingleTurn("Graphiti-TenantA", graphitiStore, tenantA, "What is the local time in Richmond?", List.of("Richmond, Virginia"), 0L));
            var futB = executor.submit(() -> resolveSingleTurn("Graphiti-TenantB", graphitiStore, tenantB, "What is the local time in Richmond?", List.of("Richmond, California"), 0L));

            BackendRun runA = futA.get();
            BackendRun runB = futB.get();
            summary.add(new MemoryCaseResult("MB-04", "Concurrent multi-tenant isolation (VA vs CA)", runA, runB));

            assertThat(runA.retrievedMemories()).noneMatch(m -> m.toLowerCase().contains("california"));
            assertThat(runB.retrievedMemories()).noneMatch(m -> m.toLowerCase().contains("virginia"));
        } finally {
            printSummaryTable();
        }
    }
    private BackendRun runPipeline(
            String label,
            LongTermMemoryStore memoryStore,
            List<String> turns,
            String query,
            List<String> expectedStops
    ) {
        String userId = label.toLowerCase() + "-" + UUID.randomUUID();
        long t0 = System.nanoTime();
        for (int i = 0; i < turns.size(); i++) {
            if (memoryStore instanceof GraphitiMemoryService g) {
                Instant refTime = Instant.now().minus(Duration.ofDays(turns.size() - 1 - i));
                g.addEpisodeAt(userId, "User: " + turns.get(i), refTime);
            } else {
                memoryStore.addConversationTurn(userId, turns.get(i), "");
            }
        }
        long ingestMs = Duration.ofNanos(System.nanoTime() - t0).toMillis();
        return resolveSingleTurn(label, memoryStore, userId, query, expectedStops, ingestMs);
    }

    private BackendRun resolveSingleTurn(
            String label,
            LongTermMemoryStore memoryStore,
            String userId,
            String query,
            List<String> expectedStops,
            long ingestMs
    ) {
        CompositeEntityResolutionAgent<GeoRouteCore> agent = new CompositeEntityResolutionAgent<GeoRouteCore>(
                plugin,
                pluginExtractor,
                FellegiSunterCandidateScorer.withDefaultPriors(solrClient),
                stateStore,
                streamBus,
                new HitlPolicyFlyweightFactory(),
                memoryStore,
                mapper,
                solrClient
        );

        String sessionId = "mem-cmp-" + label.toLowerCase() + "-" + UUID.randomUUID();
        stateStore.initialize(userId, sessionId, query);

        long t0 = System.nanoTime();
        ResolutionOutcome<GeoRouteCore> outcome = agent.resolveTurn(
                stateStore.load(userId, sessionId).orElseThrow(), "", false
        );
        long resolveMs = Duration.ofNanos(System.nanoTime() - t0).toMillis();

        List<String> memories = memoryStore.searchMemories(userId, query, 5);
        List<String> stops = outcome.entity() != null && outcome.entity().coreSchema() != null
                ? outcome.entity().coreSchema().stops().stream().map(s -> s.city() + ", " + s.state()).toList()
                : List.of();
        String status = stateStore.load(userId, sessionId).map(s -> s.status()).orElse("UNKNOWN");
        boolean accurate = stops.equals(expectedStops);

        return new BackendRun(label, status, ingestMs, resolveMs, memories, stops, accurate);
    }

    @org.junit.jupiter.api.AfterAll
    void printSummaryTable() {
        if (summary.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("\n==================== MEM0 vs. GRAPHITI (FALKORDB) COMPARISON ====================\n");
        for (MemoryCaseResult r : summary) {
            sb.append(String.format("%-6s | %-48s%n", r.caseId(), r.scenario()));
            sb.append(String.format("       | %-16s: status=%-14s ingest=%5dms resolve=%5dms acc=%-5s stops=%s memories=%s%n",
                    r.mem0().backend(), r.mem0().status(), r.mem0().ingestMs(), r.mem0().resolveMs(),
                    r.mem0().accurate(), r.mem0().resolvedStops(), r.mem0().retrievedMemories()));
            sb.append(String.format("       | %-16s: status=%-14s ingest=%5dms resolve=%5dms acc=%-5s stops=%s memories=%s%n",
                    r.graphiti().backend(), r.graphiti().status(), r.graphiti().ingestMs(), r.graphiti().resolveMs(),
                    r.graphiti().accurate(), r.graphiti().resolvedStops(), r.graphiti().retrievedMemories()));
        }
        sb.append("===================================================================================\n");
        log.info("{}", sb);
    }

}
