package com.example.geotime.blackboard.store;

import com.example.geotime.blackboard.model.BlackboardState;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.UnaryOperator;

@Component
public class BlackboardStateStore {

    private static final Duration SESSION_TTL = Duration.ofMinutes(30);
    private static final int MAX_CAS_RETRIES = 5;

    private static final String CAS_LUA_SCRIPT = """
            local current = redis.call('HGET', KEYS[1], 'version')
            if not current then
                if tonumber(ARGV[1]) ~= 0 then return -1 end
            elseif tonumber(current) ~= tonumber(ARGV[1]) then
                return -1
            end
            local nextVer = tonumber(ARGV[1]) + 1
            redis.call('HSET', KEYS[1],
                'version', tostring(nextVer),
                'sessionId', ARGV[2],
                'userId', ARGV[3],
                'status', ARGV[4],
                'query', ARGV[5],
                'slotsJson', ARGV[6],
                'contributorsJson', ARGV[7],
                'updatedAt', ARGV[8]
            )
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[9]))
            return nextVer
            """;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final DefaultRedisScript<Long> casScript;

    public BlackboardStateStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.casScript = new DefaultRedisScript<>(CAS_LUA_SCRIPT, Long.class);
    }

    public String stateKey(String userId, String sessionId) {
        String safeUser = (userId == null || userId.isBlank()) ? "anonymous" : userId;
        return "bb:state:" + safeUser + ":" + sessionId;
    }

    public Optional<BlackboardState> load(String userId, String sessionId) {
        Map<Object, Object> raw = redisTemplate.opsForHash().entries(stateKey(userId, sessionId));
        if (raw.isEmpty()) return Optional.empty();
        try {
            long version = Long.parseLong(String.valueOf(raw.getOrDefault("version", "1")));
            String status = String.valueOf(raw.getOrDefault("status", "OPEN"));
            String query = String.valueOf(raw.getOrDefault("query", ""));
            Map<String, Object> slots = objectMapper.readValue(
                    String.valueOf(raw.getOrDefault("slotsJson", "{}")), new TypeReference<>() {});
            List<String> contributors = objectMapper.readValue(
                    String.valueOf(raw.getOrDefault("contributorsJson", "[]")), new TypeReference<>() {});
            Instant updatedAt = Instant.parse(String.valueOf(raw.getOrDefault("updatedAt", Instant.now().toString())));
            return Optional.of(new BlackboardState(sessionId, userId, version, status, query, slots, contributors, updatedAt));
        } catch (Exception e) {
            throw new IllegalStateException("Corrupted Blackboard state in Redis for session=" + sessionId, e);
        }
    }

    public BlackboardState initialize(String userId, String sessionId, String query) {
        return compareAndSwap(0L, BlackboardState.initial(sessionId, userId, query));
    }

    public BlackboardState initializeOrAppendTurn(String userId, String sessionId, String query) {
        Optional<BlackboardState> existing = load(userId, sessionId);
        if (existing.isEmpty()) {
            Map<String, Object> initialSlots = Map.of("chatHistory", List.of(Map.of("role", "user", "text", query)));
            BlackboardState base = BlackboardState.initial(sessionId, userId, query);
            return compareAndSwap(0L, new BlackboardState(
                    base.sessionId(), base.userId(), 0L, "OPEN", query, initialSlots, List.of(), base.updatedAt()
            ));
        }
        BlackboardState curr = existing.get();
        Map<String, Object> nextSlots = new LinkedHashMap<>(curr.slots());
        List<Map<String, String>> history = new ArrayList<>();
        if (nextSlots.get("chatHistory") instanceof List<?> rawHist) {
            for (Object item : rawHist) {
                if (item instanceof Map<?, ?> m) {
                    history.add(Map.of("role", String.valueOf(m.get("role")), "text", String.valueOf(m.get("text"))));
                }
            }
        }
        history.add(Map.of("role", "user", "text", query));
        nextSlots.put("chatHistory", history);
        if (nextSlots.containsKey("geo")) nextSlots.put("priorGeo", nextSlots.get("geo"));
        nextSlots.remove("time");
        nextSlots.remove("sightseeing");
        nextSlots.remove("synthesis");
        return compareAndSwap(curr.version(), new BlackboardState(
                curr.sessionId(), curr.userId(), curr.version(), "OPEN", query,
                nextSlots, curr.contributors(), Instant.now()
        ));
    }

    public BlackboardState compareAndSwap(long expectedVersion, BlackboardState nextState) {
        try {
            String slotsJson = objectMapper.writeValueAsString(nextState.slots());
            String contribJson = objectMapper.writeValueAsString(nextState.contributors());
            String nowIso = Instant.now().toString();

            Long nextVersion = redisTemplate.execute(
                    casScript,
                    List.of(stateKey(nextState.userId(), nextState.sessionId())),
                    String.valueOf(expectedVersion), nextState.sessionId(), nextState.userId(),
                    nextState.status(), nextState.query(), slotsJson, contribJson, nowIso,
                    String.valueOf(SESSION_TTL.toSeconds())
            );
            if (nextVersion == null || nextVersion < 0) {
                throw new OptimisticLockConflictException("CAS conflict on session=" + nextState.sessionId());
            }
            return new BlackboardState(
                    nextState.sessionId(), nextState.userId(), nextVersion, nextState.status(),
                    nextState.query(), Map.copyOf(nextState.slots()), List.copyOf(nextState.contributors()),
                    Instant.parse(nowIso)
            );
        } catch (OptimisticLockConflictException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed executing Lua CAS on Redis Blackboard", e);
        }
    }

    public BlackboardState mergeSlotWithRetry(
            String userId, String sessionId, String agentName,
            String slotKey, Object slotValue, UnaryOperator<BlackboardState> statusTransition
    ) {
        for (int attempt = 1; attempt <= MAX_CAS_RETRIES; attempt++) {
            BlackboardState current = load(userId, sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("Blackboard session not found: " + sessionId));
            Map<String, Object> updatedSlots = new LinkedHashMap<>(current.slots());
            updatedSlots.put(slotKey, slotValue);
            List<String> updatedContributors = new ArrayList<>(current.contributors());
            if (!updatedContributors.contains(agentName)) updatedContributors.add(agentName);

            BlackboardState candidate = statusTransition.apply(new BlackboardState(
                    current.sessionId(), current.userId(), current.version(), current.status(),
                    current.query(), updatedSlots, updatedContributors, Instant.now()
            ));
            try {
                return compareAndSwap(current.version(), candidate);
            } catch (OptimisticLockConflictException conflict) {
                if (attempt == MAX_CAS_RETRIES) throw conflict;
            }
        }
        throw new OptimisticLockConflictException("Exhausted CAS retries for session=" + sessionId);
    }
}
