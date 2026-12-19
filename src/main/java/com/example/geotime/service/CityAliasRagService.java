package com.example.geotime.service;

import io.micrometer.observation.annotation.Observed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class CityAliasRagService {

    private static final Logger log = LoggerFactory.getLogger(CityAliasRagService.class);
    private final VectorStore vectorStore;
    private final JdbcTemplate jdbcTemplate;
    private final Map<String, String> pendingTypoQueries = new ConcurrentHashMap<>();

    public record AliasMatch(String canonical, double score, String confidenceTier) {}

    public CityAliasRagService(VectorStore vectorStore, JdbcTemplate jdbcTemplate) {
        this.vectorStore = vectorStore;
        this.jdbcTemplate = jdbcTemplate;
    }

    public void trackPendingTypo(String checkpointId, String originalQuery) {
        if (checkpointId != null && originalQuery != null && !originalQuery.isBlank()) {
            pendingTypoQueries.put(checkpointId, originalQuery.trim());
        }
    }

    public String consumePendingTypo(String checkpointId) {
        return checkpointId != null ? pendingTypoQueries.remove(checkpointId) : null;
    }

    @Observed(name = "agent.self-learning.upsert-alias")
    public void learnConfirmedAlias(String originalQuery, String canonicalCityState) {
        if (originalQuery == null || originalQuery.isBlank() || canonicalCityState == null || !canonicalCityState.contains(",")) {
            return;
        }
        String normalizedAlias = originalQuery.trim().toLowerCase();
        String canonical = canonicalCityState.trim();

        // 1. Persist to PostgreSQL so learned aliases survive Milvus resets
        jdbcTemplate.update(
            """
            INSERT INTO learned_city_aliases (alias_text, canonical_city_state, confirmation_count, updated_at)
            VALUES (?, ?, 1, CURRENT_TIMESTAMP)
            ON CONFLICT (alias_text) DO UPDATE
            SET canonical_city_state = EXCLUDED.canonical_city_state,
                confirmation_count = learned_city_aliases.confirmation_count + 1,
                updated_at = CURRENT_TIMESTAMP
            """,
            normalizedAlias,
            canonical
        );

        // 2. Upsert into Milvus vector store so future queries hit HIGH confidence (>= 0.82)
        vectorStore.add(List.of(
            new Document(originalQuery.trim(), Map.of("canonical", canonical, "source", "user_confirmed_hitl"))
        ));

        log.info("SELF-LEARNING: Persisted & indexed confirmed alias '{}' -> '{}'", originalQuery.trim(), canonical);
    }

    @Bean
    public ApplicationRunner seedMilvusCityAliases() {
        return args -> {
            jdbcTemplate.execute(
                """
                CREATE TABLE IF NOT EXISTS learned_city_aliases (
                    alias_text VARCHAR(255) PRIMARY KEY,
                    canonical_city_state VARCHAR(255) NOT NULL,
                    confirmation_count INT NOT NULL DEFAULT 1,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """
            );

            List<Document> existing = vectorStore.similaritySearch(
                SearchRequest.builder().query("The Big Easy").topK(1).build()
            );
            if (!existing.isEmpty()) {
                log.info("Milvus collection 'city_aliases' already seeded.");
                return;
            }

            List<Document> aliases = new java.util.ArrayList<>(List.of(
                new Document("The Big Easy, Crescent City, NOLA, MSY airport", Map.of("canonical", "New Orleans, Louisiana")),
                new Document("Music City, Smashville, BNA airport", Map.of("canonical", "Nashville, Tennessee")),
                new Document("Motor City, Motown, Hockeytown, DTW airport", Map.of("canonical", "Detroit, Michigan")),
                new Document("The Windy City, Chi-Town, Second City, ORD airport", Map.of("canonical", "Chicago, Illinois")),
                new Document("The Big Apple, Gotham, Empire City, JFK airport", Map.of("canonical", "New York, New York")),
                new Document("Beantown, The Hub, Cradle of Liberty, BOS airport", Map.of("canonical", "Boston, Massachusetts")),
                new Document("Emerald City, Jet City, Rain City, SEA airport", Map.of("canonical", "Seattle, Washington")),
                new Document("Mile High City, Queen City of the Plains, DEN airport", Map.of("canonical", "Denver, Colorado")),
                new Document("City of Brotherly Love, Philly, PHL airport", Map.of("canonical", "Philadelphia, Pennsylvania")),
                new Document("Space City, H-Town, Bayou City, IAH airport", Map.of("canonical", "Houston, Texas")),
                new Document("The Magic City, 305, Vice City, MIA airport", Map.of("canonical", "Miami, Florida")),
                new Document("City of Angels, Tinseltown, LA, LAX airport", Map.of("canonical", "Los Angeles, California")),
                new Document("Sin City, Entertainment Capital of the World, LAS airport", Map.of("canonical", "Las Vegas, Nevada")),
                new Document("Steel City, City of Bridges, Iron City, PIT airport", Map.of("canonical", "Pittsburgh, Pennsylvania")),
                new Document("River City, RVA, Capital of the Confederacy, RIC airport", Map.of("canonical", "Richmond, Virginia"))
            ));

            // Replay any previously learned aliases from Postgres into Milvus on fresh collection init
            jdbcTemplate.query(
                "SELECT alias_text, canonical_city_state FROM learned_city_aliases",
                rs -> {
                    aliases.add(new Document(
                        rs.getString("alias_text"),
                        Map.of("canonical", rs.getString("canonical_city_state"), "source", "postgres_replay")
                    ));
                }
            );

            vectorStore.add(aliases);
            log.info("Seeded {} total U.S. city aliases into Milvus vector store!", aliases.size());
        };
    }


	@Tool(description = "Semantic RAG fallback tool: resolves U.S. city nicknames, cultural aliases, or airport codes (e.g., 'The Big Easy', 'Music City', 'Motor City') into canonical 'City, State' format using Milvus vector similarity.")
	public String resolveCityAlias(
			@ToolParam(description = "The city nickname, cultural alias, or airport code to resolve") String aliasQuery) {
		AliasMatch match = resolveCityAliasWithConfidence(aliasQuery);
		return switch (match.confidenceTier()) {
		case "HIGH" -> match.canonical();
		case "TYPO_WARNING" ->
			"TYPO_WARNING:" + match.canonical() + " (score=" + String.format("%.2f", match.score()) + ")";
		default -> "";
		};
	}

	private static final Map<String, String> KNOWN_ALIASES = Map.ofEntries(
			Map.entry("the big easy", "New Orleans, Louisiana"), Map.entry("crescent city", "New Orleans, Louisiana"),
			Map.entry("nola", "New Orleans, Louisiana"), Map.entry("music city", "Nashville, Tennessee"),
			Map.entry("motor city", "Detroit, Michigan"), Map.entry("motown", "Detroit, Michigan"),
			Map.entry("the windy city", "Chicago, Illinois"), Map.entry("windy city", "Chicago, Illinois"),
			Map.entry("the big apple", "New York, New York"), Map.entry("gotham", "New York, New York"),
			Map.entry("gotham city", "New York, New York"), Map.entry("beantown", "Boston, Massachusetts"),
			Map.entry("emerald city", "Seattle, Washington"), Map.entry("mile high city", "Denver, Colorado"),
			Map.entry("space city", "Houston, Texas"), Map.entry("magic city", "Miami, Florida"),
			Map.entry("city of angels", "Los Angeles, California"), Map.entry("sin city", "Las Vegas, Nevada"),
			Map.entry("steel city", "Pittsburgh, Pennsylvania"), Map.entry("river city", "Richmond, Virginia"));

	@Observed(name = "agent.stage.3.rag-fallback")
	public AliasMatch resolveCityAliasWithConfidence(String aliasQuery) {
		String cleanedQuery = aliasQuery == null ? "" : aliasQuery.replaceAll("[0-9]+$", "").trim();
		if (cleanedQuery.isEmpty()) {
			return new AliasMatch("", 0.0, "NONE");
		}

		List<Document> matches = vectorStore.similaritySearch(
				SearchRequest.builder().query(cleanedQuery).topK(1).similarityThreshold(0.75).build());

		if (!matches.isEmpty()) {
			Document best = matches.get(0);
			double score = best.getScore() != null ? best.getScore() : 0.0;
			String canonical = String.valueOf(best.getMetadata().get("canonical"));
			String tier = score >= 0.82 ? "HIGH" : "TYPO_WARNING";
			log.info("MILVUS RAG [{}]: '{}' -> '{}' (score={})", tier, cleanedQuery, canonical, score);
			return new AliasMatch(canonical, score, tier);
		}

		String lower = cleanedQuery.toLowerCase();
		for (Map.Entry<String, String> entry : KNOWN_ALIASES.entrySet()) {
			int dist = levenshteinDistance(lower, entry.getKey());
			int maxAllowed = entry.getKey().length() >= 8 ? 2 : 1;
			if (dist <= maxAllowed) {
				double syntheticScore = Math.max(0.65, 1.0 - (dist / (double) entry.getKey().length()));
				log.info("TYPO FALLBACK [TYPO_WARNING]: '{}' ~= '{}' -> '{}' (distance={}, score={})", cleanedQuery,
						entry.getKey(), entry.getValue(), dist, String.format("%.2f", syntheticScore));
				return new AliasMatch(entry.getValue(), syntheticScore, "TYPO_WARNING");
			}
		}

		log.info("Milvus RAG & typo fallback found no match for '{}'", cleanedQuery);
		return new AliasMatch("", 0.0, "NONE");
	}

	private int levenshteinDistance(String a, String b) {
		int[][] dp = new int[a.length() + 1][b.length() + 1];
		for (int i = 0; i <= a.length(); i++)
			dp[i][0] = i;
		for (int j = 0; j <= b.length(); j++)
			dp[0][j] = j;
		for (int i = 1; i <= a.length(); i++) {
			for (int j = 1; j <= b.length(); j++) {
				int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
				dp[i][j] = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
			}
		}
		return dp[a.length()][b.length()];
	}
}
