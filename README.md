# Prism: LLM Gateway and Semantic Cache (Spring Boot + Spring AI)

Prism sits between your applications and LLM providers. It gives every team one OpenAI-compatible endpoint and handles virtual keys, rate limits, budgets, smart routing, retries and failover, streaming, cost metering and a per-tenant semantic cache. A small ops console shows usage, traffic and cache stats.

**Stack:** Java 21 · Spring Boot 3.4 (Spring MVC on virtual threads) · **Spring AI 1.0** · H2 (embedded, file-backed) · JdbcTemplate

**Where Spring AI is used:**

| Spring AI piece | Role in Prism |
|---|---|
| `OpenAiApi` (spring-ai-openai) | the **provider adapter**: every upstream call, streaming and non-streaming, goes through it, so any OpenAI-compatible provider (the mocks, OpenAI, Ollama, vLLM, OpenRouter) is a config change |
| `EmbeddingModel` | the **semantic cache** depends only on this interface. The default is an offline `ConceptEmbeddingModel`; `prism.embedder=openai` swaps in Spring AI's `OpenAiEmbeddingModel` |
| `ChatCompletionChunk` stream (`Flux`) | streaming pass-through, with Reactor timeouts on every gap between chunks |

---

## Quick start

**Requirements:** Java 21 (set `JAVA_HOME` to it) and Node 20+. Maven is **not** needed: the Maven wrapper (`mvnw`) downloads it.

### 1. Backend (Spring Boot), terminal 1

```bash
mvnw spring-boot:run        # Windows (cmd / PowerShell: .\mvnw spring-boot:run)
./mvnw spring-boot:run      # macOS / Linux
```

This starts the gateway on **:8080** and also the two mock AI providers, alpha (:9001) and beta (:9002).
Set `prism.start-mocks: false` in `application.yml` if you run the mocks yourself.

### 2. Frontend (React), terminal 2

```bash
cd frontend
npm install                 # first time only
npm run dev                 # http://localhost:5173
```

The dev server forwards API calls to the backend, so open **<http://localhost:5173>**.
A built copy of the console is also served by the backend at <http://localhost:8080/app/> (admin token `prism-admin-demo`).

### Other commands

```bash
mvnw test                   # unit + integration tests
mvnw package                # builds target/prism-gateway.jar
java -jar target/prism-gateway.jar          # run the built jar (mocks start too)
```

**In IntelliJ IDEA / VS Code:** open this folder as a Maven project and run `PrismApplication`.

First request:

```bash
curl -i http://localhost:8080/v1/chat/completions   -H "Authorization: Bearer prism-sk-search-1a2b3c" -H "Content-Type: application/json"   -d '{"model":"fast","messages":[{"role":"user","content":"What is a message queue?"}]}'
```

### Verify

```bash
mvnw test
java -jar target/prism-gateway.jar smoke --url http://localhost:8080 --key prism-sk-search-1a2b3c --model fast
java -jar target/prism-gateway.jar load  --url http://localhost:8080 --key prism-sk-free-7g8h9i --model fast \
        --requests 30 --concurrency 10 --rpm-limit 10
curl -s -H 'X-Admin-Token: prism-admin-demo' 'http://localhost:8080/admin/usage?key=prism-sk-free-7g8h9i'
java -jar target/prism-gateway.jar eval                                   # routing eval, one command
java -jar target/prism-gateway.jar eval data/routing_eval_holdout.jsonl   # unseen prompts
```

Record these outputs in `VERIFICATION.md` (template included).

### Configuration (`src/main/resources/application.yml`)

| Property | Default | Purpose |
|---|---|---|
| `spring.datasource.url` | `jdbc:h2:file:./prism-db/prism` | keys, logs, usage and cache survive restarts |
| `prism.admin-token` / `PRISM_ADMIN_TOKEN` | `prism-admin-demo` | admin API and console token |
| `prism.connect-timeout` | `1s` | upstream connect timeout |
| `prism.read-timeout` | `2500ms` | time to first byte, and the longest gap allowed between stream chunks |
| `prism.max-upstream-connections` | `16` | concurrent calls per provider; excess requests queue |
| `prism.pool-timeout` | `10s` | longest a request queues for a provider slot |
| `prism.cache-ttl` / `prism.cache-max-entries-per-key` | `1h` / `500` | cache eviction |
| `prism.embedder` | `concept` | `concept` (offline) or `openai` (needs `OPENAI_API_KEY`) |
| `PRISM_<PROVIDER>_API_KEY` / `_BASE_URL` | from config | provider secrets and URLs, kept out of the repo |

Seed data lives in `data/`: `model_pricing.json`, `seed_keys.json`, and `gateway_config.json` (falling back to `gateway_config.sample.json`). Tenants are inserted once (insert-if-missing). To add a real provider, add it to `providers` in the config, add its models to the price table, and point an alias at them.

---

## Architecture

```mermaid
flowchart LR
    App[Client app] -->|POST /v1/chat/completions<br/>Bearer virtual key| GW

    subgraph GW[Prism - GatewayService]
      direction TB
      A[1 Auth<br/>virtual key] --> V[2 Validate body]
      V --> R[3 Resolve alias]
      R --> L[4 Allowlist]
      L --> B[5 Budget<br/>1 row read]
      B --> RL[6 Rate limit<br/>atomic sliding window]
      RL --> AU[7 DifficultyRouter<br/>auto only]
      AU --> C{8 SemanticCache<br/>Spring AI EmbeddingModel}
      C -->|hit, $0| OUT[Response + x-prism-* headers]
      C -->|miss| CH[9 Provider chain<br/>retry + backoff, then fallback]
      CH --> M[CostCalculator<br/>BigDecimal]
      M --> OUT
    end

    CH -->|SpringAiOpenAiAdapter<br/>OpenAiApi + timeouts| P1[(alpha<br/>primary)]
    CH -.->|on 503 / 429 / timeout| P2[(beta<br/>fallback)]
    M --> DB[(H2<br/>keys, logs, usage, cache)]
    DB --> Console[AdminController + console]
```

```
src/main/java/io/prism/gateway/
├── PrismApplication.java   entry point (also runs the tools: mock, smoke, load, eval)
├── controller/   HTTP endpoints: ChatCompletionsController (/v1/chat/completions), AdminController (/admin/*), ConsoleController (/app/)
├── service/      business logic: GatewayService (request pipeline), SemanticCache, CachePolicy,
│                 DifficultyRouter (auto routing), CostCalculator, SlidingWindowRateLimiter
├── repository/   database: GatewayRepository (JdbcTemplate on H2)
├── provider/     calls to AI providers: ProviderAdapter, SpringAiOpenAiAdapter, UpstreamException,
│                 ProviderHealth, ProviderRegistry, ConceptEmbeddingModel + ConceptEncoder (offline embeddings)
├── config/       setup: PrismProperties, GatewayConfig (reads data/*.json), GatewayBeans (wiring), MockProvidersStarter
└── tools/        command-line tools: MockProvider, SmokeTest, LoadTest, RoutingEval, Args, Json
src/main/resources/  application.yml, schema.sql, static/app/ (built React console)
src/test/java/...    UnitTests, GatewayIntegrationTest (in-process fake providers)
frontend/            React + TypeScript console source (Vite)
```

---

## API

### Data plane (OpenAI-compatible)

`POST /v1/chat/completions` with `Authorization: Bearer <virtual-key>`. Models: `fast`, `smart`, `auto`, or a raw model name on the key's allowlist. Supported fields: `model`, `messages`, `stream`, `temperature`.

Headers on **every** response, including errors:

| Header | Value |
|---|---|
| `x-prism-provider` | `alpha/alpha-small`; `cache:alpha/alpha-small` for a hit; `none` for a rejection |
| `x-prism-cache` | `hit` or `miss` |
| `x-prism-fallback` | `true` only if a fallback model served the request |
| `x-prism-cost-usd` | this request's cost (`0` on hits). Left out of streaming responses because the cost isn't known when headers go out; the final cost is in the log and usage API |

| Case | Status | `error.type` |
|---|---|---|
| Missing/unknown key | 401 | `authentication_error` |
| Bad body / empty messages | 400 | `invalid_request_error` |
| Unknown model or alias | 404 | `not_found_error` |
| Model not on allowlist | 403 | `model_not_allowed` |
| Monthly budget exhausted | 402 | `budget_exceeded` |
| Requests/minute exceeded | 429 + `Retry-After` | `rate_limit_exceeded` |
| Every provider failed | 502 | `upstream_error` |

### Admin plane (header `X-Admin-Token`, or `?token=`)

| Route | Returns |
|---|---|
| `GET /admin/usage?key=&from=YYYY-MM-DD&to=YYYY-MM-DD` | requests, cache hits, rejections, tokens and cost for the window (default: this month) |
| `GET /admin/logs?key=&limit=` | recent request log entries, newest first |
| `GET /admin/cache/stats` | hits, misses and hit rate, overall and per key |
| `GET /admin/keys` | per-key month-to-date usage against budget and limits |
| `GET /admin/providers/health` | per-provider error rate and p95 over the last 60 s |
| `GET /admin/route?prompt=` | the `auto` decision for a prompt |
| `GET /admin/routing-eval` | routing eval report as JSON |

---

## Ops console (React)

Served by the gateway at **<http://localhost:8080/app/>**. Source in `frontend/` (React 19, TypeScript, Vite, Recharts).

| Page | What it shows |
|---|---|
| Overview | **Where requests went**: recent traffic refracting through a prism into one ray per destination (fast, smart, fallbacks, cache, rejected, failed). Ray thickness is share; a pulse runs along a ray as each new request lands. Plus month-to-date spend, cache hit rate, p50/p95 latency, failovers, per-minute traffic, team budgets and provider health |
| Requests | The request log with team and outcome filters. Select a row to see tokens, cost, latency split (provider vs Prism), retries and the routing signals that chose the tier |
| Playground | Send real requests as any team, with live token streaming, the `x-prism-*` results, time to first token, a live preview of the `auto` decision, and sample prompts for routing and cache demos |
| Cache | Hit rate per team, stored answers, recent hits with their similarity |
| Failover drills | Set alpha or beta to Healthy, Down, Slow, Flaky or Rate limited with one click, then send test requests and watch them fail over |
| Settings | Admin token (kept in the browser) |

**Develop it** (hot reload, proxies the gateway and both mocks, so the drills page works):

```bash
cd frontend
npm install
npm run dev            # http://localhost:5173
npm run build:spring   # rebuild into src/main/resources/static/app, then mvn package
```

The failover drill buttons talk to the mock providers' `/admin/config`, which needs the dev server's proxy; under `/app/` that page explains how to start it.

**Design:** a cool "lab glass" light theme in which colour is reserved for routes, so the same teal, indigo, amber, violet and rose mean the same destination on every page. Type is Schibsted Grotesk throughout, with tabular figures on numbers only; JetBrains Mono appears only for real code values. Motion is limited to the prism pulses and the drawer, and both respect reduced-motion settings.

---

## Design decisions

### Why Spring MVC on virtual threads (not WebFlux)
Each request is plain, readable blocking code in `GatewayService`: check, check, call, meter. Java 21 virtual threads make a thread per request cheap, including long streams, so there is no reactive plumbing in the core. Reactor appears only inside the adapter, where Spring AI's streaming client returns a `Flux`; the adapter turns it into a blocking iterator (`toStream`).

### Why `OpenAiApi` and not `ChatModel`
`ChatModel` is the right abstraction for an *application*. A *gateway* needs the provider's exact token usage, ids and chunk boundaries passed through untouched, and must own retries itself. `OpenAiApi` returns raw usage, does no hidden retries and exposes the raw chunk stream. `ProviderAdapter` is still an interface, so a `ChatModel`-based adapter (Anthropic, Bedrock, Vertex) can be added next to it.

### Admission order
Auth, then body validation, alias resolution, allowlist, **budget**, **rate limit**, cache, and finally upstream. The cheapest checks run first. Budget comes before the rate limiter so a request rejected for budget doesn't use up a slot. Cache hits count toward the rate limit.

### Rate limiting
A sliding window of timestamps per key, in memory. The prune, compare and append steps run inside one per-key lock, so there's no read-then-write gap. A unit test races 200 virtual threads against a limit of 10 and requires exactly 10 to be admitted.

### Budgets and metering
* Cost = provider-reported `prompt_tokens × input price + completion_tokens × output price`, computed in `BigDecimal` at 10 decimal places. Token counts sent by the client are never trusted. Header and store use the same scale, so summed headers reconcile exactly with `/admin/usage`.
* `usage_monthly` holds one row per key per calendar month (UTC). The budget check reads that one row. Increments are single `UPDATE … SET x = x + ?` statements under a lock, so concurrent requests are always both counted. A new month starts a new row, so budgets reset automatically.
* **Overshoot policy:** a request is admitted while `spent < budget`. Requests already admitted, and in-flight streams, finish and are billed, so a key can overshoot by up to the cost of its concurrently admitted requests. The budget-demo key shows this: the first request is admitted at $0 spent, and every later one gets `budget_exceeded`.

### Routing, retries and failover
* `fast` means `alpha-small`, falling back to `beta-small`. `smart` means `alpha-large`, falling back to `beta-large`.
* **Retry on the same provider** for 500/502/504: 3 attempts, exponential backoff (200 ms, 400 ms).
* **Move straight to the next provider** on 503, 429, a timeout, a connection failure, or when that provider's connection budget is full.
* Timeouts: connect 1 s; read 2.5 s for non-streaming calls (JDK HttpClient), and time-to-first-byte plus every gap between chunks for streams (Netty `responseTimeout` and Reactor `timeout`). A silent provider can't hang a client.
* Recovery is immediate: every request tries the primary first.

### Streaming
* `openStream` blocks only until the **first chunk** arrives, so failover still works before any byte reaches the client. Then each chunk is written and flushed as it arrives.
* Usage comes from the final upstream chunk and is billed and logged when the stream ends, including when the client disconnects (`client_disconnected`).
* **Mid-stream failure:** Prism sends a `data: {"error": …}` event and then `data: [DONE]`, and logs `upstream_error_midstream`. It never splices in another provider's output.

### Smart routing (`auto`)
`DifficultyRouter` uses engineered signals and no model call.
1. **Find the task:** quoted passages are stripped and only sentences that ask for something are kept. A 65-word roster ending *"Who is on call this Thursday?"* is judged on those 6 words.
2. **Score it:** positive signals are proofs, estimation or justification, design or planning, trade-offs, comparison, causal *why*, algorithms, distributed systems, diagnosis and multi-part output. Negative signals are translate, convert, extract, rewrite, definitions, lookups, yes/no arithmetic and one-line outputs. Length adds at most +0.5.
3. A score of 2.0 or more goes to `smart`; anything lower goes to `fast`. Every signal that fired is stored in `route_reason`.

### Semantic cache
* **Embedding:** `ConceptEmbeddingModel`, a Spring AI `EmbeddingModel`. It drops framing words, maps synonyms to one concept (*money back* → `refund`, *two-factor* → `twofa`), lightly stems, and feature-hashes the concepts into a 4,096-dim unit vector. Cosine similarity then equals concept overlap. It runs offline and is deterministic.
* **Thresholds** come from each key (search 0.92, free-tier 0.85). Both paraphrase pairs score 1.00; the 2FA near-miss scores 0.67.
* **Scope:** `(virtual_key, requested model + system-prompt hash)`. A lookup reads only the caller's rows, so there is no cross-tenant path.
* **Only** successful, single-turn prompts are cached. Multi-turn conversations and time-sensitive prompts (*current, today, latest, status of*) bypass the cache. Hits cost $0 and report `usage: 0`. Streaming hits are replayed as SSE.
* **Eviction:** 1 h TTL plus a cap of 500 entries per key (oldest first).

### Logging and secrets
Every request is logged, rejections included. Prompt and response bodies are not logged (the cache keeps single-turn ones for up to 1 h). The key presented in a failed auth attempt is never logged. Provider keys appear only in the outgoing `Authorization` header; `ProviderSpec.toString()` masks them, and error messages name the provider and status only.

---

## Demo walkthrough (explainer video)

| # | Show | How |
|---|---|---|
| 1 | Request and headers | `curl -i`, search key, `fast` |
| 2 | Streaming | same with `"stream": true` and `curl -N` |
| 3 | Semantic cache | `req_cache_a1` → `req_cache_a2` (hit, $0) → `req_cache_a3` (miss) |
| 4 | Smart routing | research key, `auto`: the √2 proof goes to `alpha-large`; the roster lookup goes to `alpha-small`; reasons show in the console |
| 5 | Rate limit | free-tier key, 12 quick requests: 10 OK, then `rate_limit_exceeded` |
| 6 | Budget | budget-demo key: first OK, second `budget_exceeded` |
| 7 | Live failover | Failover drills page, or `curl -X POST localhost:9001/admin/config -d '{"mode":"down"}'`: served by beta with `x-prism-fallback: true`; `latency_ms: 3000` shows the timeout; restore and traffic returns to alpha |
| 8 | Console | `/app/`: the prism on Overview while you send traffic from the Playground, then the Failover drills page for steps 7 and the Requests drawer for route reasons |

---

## Known limitations

* **Single instance:** rate-limit windows and provider health are in memory. Several replicas would need a shared store (for example Redis with an atomic Lua sliding window).
* **H2** suits a demo. Production would use Postgres for logs and usage, with Redis counters for budget checks.
* **Budget overshoot** is bounded by the cost of concurrently admitted requests; there is no cost reservation at admission.
* **The router is heuristic:** 100% on the provided 20 prompts (the set it was designed against) but 8/12 on a held-out set written afterwards. The misses are vocabulary gaps: "show that", "likely causes", "weigh", and "short" used as an adjective.
* **The cache embedder is lexical.** Deeper rewordings miss. Spring AI's `OpenAiEmbeddingModel` is a one-line switch (thresholds need re-tuning).
* **Cache lookup is a linear scan** over the caller's own entries (up to 500 vectors of 4,096 floats). That's fine for a demo. At scale, Spring AI's `VectorStore` (PgVector, Redis) with a `virtual_key` metadata filter is the drop-in upgrade.
* Provider health is reported but not used to skip a degraded provider. Tokens-per-minute limits are stored but not enforced. Only `model`, `messages`, `stream` and `temperature` are forwarded upstream.
