# Beyond Toy Chatbots: Context Engineering, Mem0 Episodic Memory, and Automated Langfuse Evals in Java 21 & Spring AI

Most AI engineering tutorials stop at a single-turn wrapper around a chat completion API. The moment you try to build a stateful, multi-agent assistant that remembers user preferences across sessions, respects strict domain guardrails, and doesn't burn thousands of redundant tokens per turn, you run straight into **Context Engineering**.

Over the past few weeks, I built and iterated on an enterprise **Java 21 + Spring Boot 3.4 + Spring AI 1.0** multi-agent travel and geographic concierge ([geo-time-adaptive-agent](https://github.com)), extracted its reusable memory and observability infrastructure into a standalone Spring Boot starter ([aiops-context-starter](https://github.com)), and wired the entire pipeline into **Langfuse** for OpenTelemetry tracing and automated LLM-as-a-Judge evaluations.

Here is the end-to-end architecture, the real token and memory bugs uncovered in production traces, and how we solved them.

---

## 1. The Architecture: Separating Short-Term State from Long-Term Memory

![Enterprise Java 21 Multi-Agent Context & Evaluation Architecture](https://githubusercontent.com)

A common mistake in agentic apps is dumping the entire chat history into a single prompt and hoping the LLM figures out what matters. Instead, this system splits state across two distinct planes:

1. **Short-Term Session State (`geotime-redis` + Redis Stream Blackboard):**
   - Coordinates specialized agents (`GeoResolverAgent`, `TimeZoneAgent`, `SightseeingAgent`, and `SynthesizerAgent`) using optimistic locking (`mergeSlotWithRetry`) and a capped 2-turn conversational buffer.
   - Supports Human-in-the-Loop (`NEEDS_DISAMBIGUATION`) pauses when a user asks about an ambiguous U.S. city (like *Springfield*) without specifying a state.
2. **Long-Term Episodic Memory (`aiops-context-starter` -> `Mem0` + `pgvector`):**
   - Persists durable user preferences and home-base locations across sessions (e.g., *"User is currently staying in Atlanta, Georgia"* or *"User prefers quiet local coffee shops over national chains"*).
3. **Durable Execution (`Temporal`):**
   - Tracks end-to-end blackboard orchestration (`InitializeAndPublish` -> `Await Blackboard Agents` -> `LoadBlackboardState`) with full step-by-step audit timelines.

![Temporal Workflow Timeline](https://githubusercontent.com)

4. **AI Gateway (`Bifrost` -> `Gemini 3.5 Flash-Lite` / `Ollama`):**
   - Routes chat completions and embeddings through a single OpenAI-compatible gateway with KV-prefix caching.
5. **Observability & Automated Evals (`Langfuse v3`):**
   - Captures clean OpenTelemetry spans, runs an automated **Hallucination** LLM-as-a-Judge on every live generation, and regression-tests changes against a 10-case Golden Dataset.

---

## 2. Seeing the Multi-Agent Blackboard in Action

When a user asks *"Currently I am in Atlanta. I want to plan a trip to UT Austin, TX"*, `GeoResolverAgent`, `TimeZoneAgent`, `SightseeingAgent`, and `SynthesizerAgent` collaborate over Redis Streams to resolve the 5 highway stops across the `America/New_York` (EST) to `America/Chicago` (CST) timezone boundary:

![Adaptive City Concierge UI](https://githubusercontent.com)

---

## 3. Three Context Engineering Pitfalls (and How Real Traces Caught Them)

Once OpenTelemetry spans started flowing into Langfuse, inspecting the raw prompts exposed three hidden issues that were inflating token costs and diluting accuracy.

### Pitfall 1: Duplicate Static System Prefixes
In `KvCachePromptBuilder`, our static domain rules were accidentally prepended to **both** the `[SYSTEM]` message and the `[USER]` message—sending the exact same architectural contract twice on every turn.

* **The Fix:** Keep `STATIC_SYSTEM_PREFIX` strictly in `[SYSTEM]` and have `buildPrompt(...)` emit only `[DYNAMIC TENANT & SESSION CONTEXT]`.
* **Result:** Prompt size dropped immediately from **3,879 tokens** to **2,951 tokens** (~24% reduction) with cleaner KV-cache prefix alignment.

### Pitfall 2: Self-Reinforcing Memory Pollution ("Echo Chamber Drift")
Originally, `SynthesizerAgent` sent both the `user` message and the `assistant` reply to Mem0 (`POST /memories`). Mem0's extraction model dutifully saved the assistant's own verbose route recommendations as permanent user facts:

> *"User was recommended a travel route itinerary from Atlanta, Georgia to New York passing through Charlotte, Richmond, and Washington D.C."*

Every subsequent turn injected 14+ multi-sentence itinerary recaps, bloating the prompt and confusing future route extraction.

* **The Fix:** Switched `Mem0MemoryService.addConversationTurn(...)` to write **user messages only** (`user-only-writes: true`), and enforced a cosine similarity cutoff (`min-score: 0.35`) plus a top-5 cap (`search-limit: 5`) on reads.
* **Result:** Compacting `blackboardSlots` (stripping full `chatHistory` transcripts and raw metadata) alongside top-5 filtered Mem0 recall brought `SynthesizerAgent` down from **3,100 tokens** to **1,373 tokens** (~$0.00097 per call), and capping `GeoResolverAgent` to the last 2 turns dropped routing prompts from **2,218 tokens** to **974 tokens** (~$0.00057 per call).

![Langfuse Tracing & Token Metrics](https://githubusercontent.com)

### Pitfall 3: Terse Prompts & Implicit Origin Recall
During testing, explicit queries like *"Currently I am in Atlanta. I want to plan a trip to UT Austin, TX"* resolved a clean 5-stop highway route. However, a terse follow-up in a new session—*"Plan trip to UT Austin"*—missed the user's stored `"Atlanta, Georgia"` fact at `minScore >= 0.35` because `"UT Austin"` had low vector similarity to `"Atlanta"`, causing the router to fall back to default `Richmond`.

* **The Fix:** Biased `GeoResolverAgent`'s Mem0 search query (`"user current city origin location " + rawQuery`) and updated the routing prompt to infer missing origins from retrieved user profile facts.

---

## 4. Zero-Boilerplate Langfuse Observability in Spring Boot

Spring AI 1.0's `log-prompt: true` logs prompts to SLF4J, but Langfuse v3's OTLP receiver expects `gen_ai.prompt` and `gen_ai.completion` span attributes. Meanwhile, Spring Security 6 floods Micrometer with `spring.security.filterchains` spans on every static asset and UI poll.

Two lightweight Micrometer hooks solved both problems without touching business logic:

```java
public class LangfuseSpanObservationFilter implements ObservationFilter {

    @Override
    public Observation.Context map(Observation.Context context) {
        if (context instanceof ChatModelObservationContext chatCtx) {
            if (chatCtx.getRequest() != null && chatCtx.getRequest().getInstructions() != null) {
                String promptText = chatCtx.getRequest().getInstructions().stream()
                        .map(msg -> "[" + msg.getMessageType().name() + "]\n" + msg.getText())
                        .collect(Collectors.joining("\n\n"));
                chatCtx.addHighCardinalityKeyValue(KeyValue.of("gen_ai.prompt", promptText));
            }
            if (chatCtx.getResponse() != null && chatCtx.getResponse().getResult() != null
                    && chatCtx.getResponse().getResult().getOutput() != null) {
                String completionText = chatCtx.getResponse().getResult().getOutput().getText();
                if (completionText != null) {
                    chatCtx.addHighCardinalityKeyValue(KeyValue.of("gen_ai.completion", completionText));
                }
            }
        }
        return context;
    }
}
```

Paired with a `LangfuseObservationPredicate` that returns `false` for `spring.security.*` and `/api/blackboard/sessions` polling requests, Langfuse traces went from 90% HTTP noise to 100% actionable AI spans.

---

## 5. Extracting a Reusable Spring Boot Starter (`aiops-context-starter`)

Once the memory and observability patterns stabilized, I extracted them into a standalone Spring Boot starter ([htotapally/aiops-context-starter](https://github.com)) built around a pluggable `LongTermMemoryStore` interface:

```java
public interface LongTermMemoryStore {
    List<String> searchMemories(String userId, String query, int limit);
    List<String> getAllMemories(String userId);
    void addConversationTurn(String userId, String userPrompt, String assistantReply);
}
```

Using `@ConditionalOnMissingBean(LongTermMemoryStore.class)`, `AiopsContextAutoConfiguration` wires `Mem0MemoryService` by default, falls back to a `NoOpMemoryStore` when `aiops.mem0.enabled=false`, and backs off cleanly if a downstream service (like an automated Java Log-to-PR pipeline) provides its own memory backend.

---

## 6. Treating Prompts Like JUnit Tests: Automated Evals & Golden Datasets

To prevent silent regressions when tweaking prompts or swapping models in Bifrost:

1. **Live Hallucination Judge:** Langfuse runs a managed **Hallucination** evaluator on incoming `chat gemini/gemini-3.5-flash-lite` observations, verifying that every coordinate, timezone, and itinerary stop is grounded in the Blackboard slots and Mem0 memories (`Hallucination: 0.00`).
2. **10-Case Golden Dataset (`evals/travel-concierge-golden.json`):** Committed directly in [geo-time-adaptive-agent](https://github.com) (with a ready-to-import CSV for Langfuse), covering single-city grounding, EST-to-CST routing, implicit Mem0 origin recall (`"Plan trip to UT Austin"`), ambiguous city HITL pauses (`Springfield`), anti-poisoning mutations, `minScore` cutoffs, and multi-tenant `userId` isolation.

---

## Explore the Code
* **Main Multi-Agent Application & Golden Dataset:** [https://github.com](https://github.com)
* **Reusable Spring Boot Context & Observability Starter:** [https://github.com](https://github.com)
