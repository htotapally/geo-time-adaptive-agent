# geo-time-mcp-server (Adaptive City & Travel Concierge)

An enterprise **Java 21 + Spring Boot 3.4 + Spring AI 1.0** multi-agent travel and geographic intelligence service built on an event-driven **Redis Stream Blackboard**, **Mem0** cross-session episodic memory, **Milvus** city-alias RAG, **Bifrost** AI gateway routing, and **Langfuse** OpenTelemetry observability & automated LLM-as-a-Judge evaluation.

---

## Architecture Overview

![Enterprise Java 21 Multi-Agent Context & Evaluation Architecture](docs/architecture.jpg)

1. **Short-Term Multi-Agent State (`geotime-redis` + Redis Stream Blackboard):**
   - Coordinates specialized agents (`GeoResolverAgent`, `TimeZoneAgent`, `SightseeingAgent`, and `SynthesizerAgent`) using optimistic locking (`mergeSlotWithRetry`) and capped 2-turn conversational history.
   - Supports Human-in-the-Loop (`NEEDS_DISAMBIGUATION`) pauses for ambiguous U.S. city names (e.g., *Springfield*).
2. **Long-Term Episodic Memory (`aiops-context-starter` -> `Mem0` + `pgvector`):**
   - Uses [`aiops-context-starter`](../aiops-context-starter) (`LongTermMemoryStore`) to persist user-only facts (preventing assistant itinerary echo-chamber pollution) and retrieve top-5 semantically relevant memories (`minScore >= 0.35`).
3. **Token-Optimized Prompt Assembly (`KvCachePromptBuilder`):**
   - Separates immutable `[SYSTEM]` domain contracts from compact `[USER]` session projections, cutting prompt overhead by ~60–70% per turn while preserving KV-prefix cacheability.
4. **Observability & Automated Evals (`Langfuse v3` + `Bifrost`):**
   - Exports clean OpenTelemetry spans (`gen_ai.prompt` / `gen_ai.completion`) while filtering out Spring Security filterchain and UI polling noise.
   - Scores live traces automatically via a Langfuse **Hallucination** LLM-as-a-Judge and includes a 10-case Golden Dataset (`evals/travel-concierge-golden.json`) for regression testing.

---

## Prerequisites

- **Docker & Docker Compose**
- **Java 21 & Maven 3.9+** *(if building locally outside Docker)*
- Running infrastructure services on your Docker network:
  - **Bifrost AI Gateway** (`http://localhost:18080`, container `mcp-bifrost-gateway:8080`)
  - **Langfuse v3** (`http://127.0.0.1:3000`)
  - **Milvus Vector DB** (`localhost:19530`)
  - **Temporal Server** (`aiops-temporal:7233`)

---

## Quick Start

### 1. Build & Start Services
Because `geo-time-mcp-server` consumes the shared [`aiops-context-starter`](../aiops-context-starter) library, `docker-compose.yml` uses the parent directory (`..`) as its build context so Stage 1 of the `Dockerfile` installs `aiops-context-starter` automatically:

```bash
cd geo-time-mcp-server
docker compose up -d --build
```

This starts:
- **`geotime-redis`** (`6379`) — Blackboard state & event stream bus
- **`mem0-pgvector`** — PostgreSQL + `pgvector` store for Mem0
- **`mem0-server`** (`8888`) — Mem0 REST memory extraction & semantic search service
- **`geo-time-mcp-server`** (`8083`) — Spring Boot MCP & Adaptive City Concierge web UI

### 2. Open the UI & Observability Dashboards
- **Adaptive City Concierge UI:** `http://127.0.0.1:8083`
- **Langfuse Tracing & Evals:** `http://127.0.0.1:3000`
- **Mem0 REST API:** `http://localhost:8888/docs`

---

## Configuration

Key environment variables configured in `docker-compose.yml` / `docker-compose.override.yml`:

| Variable | Default | Description |
| :--- | :--- | :--- |
| `SPRING_AI_OPENAI_BASE_URL` | `http://mcp-bifrost-gateway:8080` | OpenAI-compatible AI gateway endpoint |
| `CHAT_MODEL` | `gemini/gemini-3.5-flash-lite` | Active chat model routed through Bifrost |
| `MEM0_BASE_URL` | `http://mem0:8000` | Internal Mem0 server URL |
| `MEM0_SEARCH_LIMIT` | `5` | Maximum top-K memories injected per turn |
| `MEM0_MIN_SCORE` | `0.35` | Minimum cosine similarity score for memory recall |
| `OTLP_TRACING_ENDPOINT` | `http://docker.internal` | Langfuse OTLP trace ingestion URL |
| `OTLP_TRACING_AUTH_HEADER` | `Basic <base64(pk:sk)>` | Langfuse project Basic auth header |

---

## Regression Evaluation (Golden Dataset)

This repository includes a 10-case Golden Dataset (`evals/travel-concierge-golden.json` and `evals/travel-concierge-golden.csv`) covering:
- **TC-01 / TC-02:** Single-city IANA timezone grounding & cross-timezone highway routing (`EST` -> `CST`).
- **TC-03 / TC-04:** Implicit origin recall from Mem0 (`"Plan trip to UT Austin"` & `"Plan trip Brown University"`).
- **TC-05:** Preference constraint enforcement (local coffee shops vs. chains).
- **TC-06 / TC-07:** Ambiguous city HITL disambiguation (`Springfield`) & short-term Blackboard follow-ups.
- **TC-08 / TC-09 / TC-10:** Itinerary mutation anti-poisoning, `MEM0_MIN_SCORE` cutoff, and multi-tenant `userId` isolation.

### Importing Into Langfuse
1. Open Langfuse (`http://127.0.0.1:3000`) -> **Datasets** -> **`+ New dataset`** (`travel-concierge-golden`).
2. Click **`Upload CSV`** and select `evals/travel-concierge-golden.csv`.
3. Map `input` -> **Input**, `expectedOutput` -> **Expected Output**, and `metadata` -> **Metadata**.

---

## Project Structure

```text
geo-time-mcp-server/
├── Dockerfile                          # Multi-stage build installing aiops-context-starter + app
├── docker-compose.yml                  # Redis, Mem0, pgvector, and Spring Boot service stack
├── docs/
│   └── architecture.jpg                # System architecture diagram
├── evals/
│   ├── travel-concierge-golden.json    # 10-case regression dataset (JSON)
│   └── travel-concierge-golden.csv     # 10-case regression dataset (Langfuse CSV import)
└── src/main/
    ├── java/com/example/geotime/
    │   ├── blackboard/
    │   │   ├── agent/                  # GeoResolverAgent, TimeZoneAgent, SightseeingAgent, SynthesizerAgent
    │   │   ├── bus/                    # RedisStreamBlackboardBus & worker loop
    │   │   ├── memory/                 # KvCachePromptBuilder & EpisodicMemoryPromoter
    │   │   └── store/                  # BlackboardStateStore (optimistic locking)
    │   ├── service/                    # CityAliasRagService (Milvus)
    │   └── tools/                      # MCP Geo & Time tools
    └── resources/
        ├── application.yml
        └── static/                     # Adaptive City Concierge frontend
```
