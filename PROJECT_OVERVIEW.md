# Distributed AI Gateway: Project Overview

Describes the code after Steps 0 to 3 of `IMPROVEMENT_PLAN.md`.

**Evidence:** the full Docker stack has been run with Ollama: key creation, chat, rate limiting, usage logging, and Redis, Postgres and provider outages. Fallback to Groq is tested against fake providers, not yet the live service. *Inferred* marks anything that follows from the code but was not observed.

---

## 0. Read this first

The first version of this document listed eight findings. All are fixed:

| # | Original finding | Now |
|---|---|---|
| 1 | The committed gateway did not compile | Import committed |
| 2 | Docker ran jars built by hand, possibly old | Multi-stage Dockerfiles build from source |
| 3 | Usage logging was not asynchronous | `@Async` is on `CostTrackingClientImpl.logUsage`, a separate bean |
| 4 | Per-key rate limits were ignored | The key's capacity is passed to the Lua script |
| 5 | Anyone could create API keys | `/admin/**` needs the `X-Admin-Secret` header |
| 6 | A missing `prompt` could trip the breakers | Rejected with 400 before reaching a provider |
| 7 | `demo.sh` rewrote itself | It runs the demo |
| 8 | The documented failover test had no effect | `demo.sh` step 7 changes the setting that is actually used |

**Still open:** no authentication on the cost service; usage records are lost if it is down; the three gateways race to create tables on an empty database (harmless logged errors); an existing database with duplicate client names cannot get the unique constraint; an old database password remains in git history and must never be reused.

---

## 1. What this project is

A small **LLM gateway**: clients call one endpoint (`POST /v1/chat`) with an API key. The gateway authenticates them, rate-limits them, sends the prompt to a primary LLM (local Ollama), falls back to a second one (Groq cloud) if that fails, and records who used what.

It is a learning and portfolio project for distributed-systems patterns: service discovery, central configuration, shared-state rate limiting, circuit breaking and load balancing.

### Modules

| Module | Port | Role | Own code |
|---|---|---|---|
| `gateway-service` | 8081 (3 copies) | Auth, rate limiting, provider routing, key creation | Nearly all the logic |
| `cost-tracking-service` | 8082 | Stores and summarises usage records | Small CRUD service |
| `eureka-server` | 8761 | Service registry | Annotation only |
| `config-server` | 8888 | Serves the YAML in `config-repo/` | Annotation only |
| `config-repo/` | | Runtime config for gateway and cost service | YAML |
| `nginx/` | 80 | Load balancer in front of the gateways | 21 lines |
| `load-test/` | | k6 script | 15 lines |

Also: Redis (6379) and PostgreSQL (5432), pinned stock images. Only Nginx is public. Eureka and the cost service are published to `127.0.0.1` only; Redis, Postgres and Config Server are not published. Each gateway also serves `/actuator/health` on 9081 inside the Docker network.

There is **no parent POM**. Each service is an independent Maven project with its own wrapper (`./mvnw`).

### Tech stack

| Area | Used |
|---|---|
| Language | Java. `gateway-service` compiles for 17, the other three for 21. All run on a Java 21 JRE image |
| Framework | Spring Boot 4.1.0, Spring Cloud 2025.1.2 |
| Web | Spring MVC (servlet, blocking), `RestTemplate` |
| Security | Spring Security, two filter chains with custom filters |
| Data | Spring Data JPA/Hibernate, PostgreSQL, Spring Data Redis, one Lua script |
| Resilience | Resilience4j circuit breaker (annotation style) |
| Infrastructure | Eureka, Config Server (native/file backend), Nginx, Docker Compose |
| Testing | 53 gateway and 5 cost service tests (JUnit, Testcontainers, fake providers); a startup test each for Eureka and Config Server; GitHub Actions on every push; k6 |

---

## 2. Architecture

```mermaid
flowchart TB
    Client[Client] -->|HTTP :80| Nginx
    Nginx -->|round robin| GW["gateway-service x3<br/>auth, rate limit, routing"]

    GW -->|JDBC: api_keys| PG[(PostgreSQL<br/>db cost_tracking)]
    GW -->|Lua token bucket| Redis[(Redis)]
    GW -->|1. primary| Ollama["Ollama on host :11434"]
    GW -->|2. fallback| Groq["Groq API (HTTPS)"]
    GW -->|"POST /internal/usage (async)"| Cost[cost-tracking-service]
    Cost -->|JDBC: usage_log| PG

    Client -.->|":8082 on this machine only, no auth"| Cost

    GW -.->|register + discover| Eureka[eureka-server]
    Cost -.->|register| Eureka
    Config[config-server] -.->|register| Eureka
    GW -.->|config at startup| Config
    Cost -.->|config at startup| Config
    Config -.-> Repo[/config-repo YAML/]
```

### Who talks to whom

| From → To | Protocol | How the address is found |
|---|---|---|
| Client → Nginx | HTTP :80 | published port |
| Nginx → gateways | HTTP :8081 | **static** list in `nginx.conf:4-8`, not Eureka |
| Gateway → cost service | HTTP, `http://cost-tracking-service/internal/usage` | **Eureka**, via the `@LoadBalanced` `RestTemplate` (`RestTemplateConfig.java:28-34`) |
| Gateway → Ollama / Groq | HTTP / HTTPS | URL from config, plain `RestTemplate` |
| Gateway → Redis | Redis protocol | `SPRING_DATA_REDIS_HOST=redis` |
| Gateway, cost → Postgres | JDBC | `SPRING_DATASOURCE_URL` env var |
| Gateway, cost → config server | HTTP | fixed `http://config-server:8888` |
| Services → Eureka | HTTP | `EUREKA_CLIENT_SERVICEURL_DEFAULTZONE` env var |

The only call that actually **uses** service discovery is gateway → cost service.

### Differences from the README diagram
- There is no separate "Circuit Breaker + Router" component. Routing is a `for` loop in `ChatServiceImpl`; breakers are annotations on the two provider classes.
- The gateway also talks to Postgres, to look up API keys.

---

## 3. End-to-end execution flow

### 3.1 Startup (`docker compose up`)

Prerequisite: a `.env` with the three required values. Docker builds the jars.

1. **Redis** and **Postgres** start. Postgres is health-checked with `pg_isready`.
2. **eureka-server** starts; healthy when `/actuator/health` answers.
3. **config-server** starts after Eureka. It reads `/config-repo` (mounted volume; the env var at `docker-compose.yml:47` overrides the hard-coded Mac path in its `application.yaml:11`).
4. **cost-tracking-service** starts after Postgres, Eureka and Config are healthy. It fetches config, Hibernate creates or updates `usage_log`, and it registers with Eureka.
5. **gateway-1/2/3** start. Each one:
   1. Reads its own `application.yaml` (name, port).
   2. Imports config from the config server (`fail-fast`; containers restart on failure).
   3. Spring builds the beans: two `RestTemplate`s with timeouts, `RedisTemplate`, the Lua script (`RedisConfig.java:23-29`), the two provider clients, services, controllers, security chain.
   4. Hibernate creates or updates `api_keys`.
   5. `@EnableAsync` is turned on (`GatewayServiceApplication.java:8`); registers with Eureka.
6. **Nginx** starts once all three gateways are healthy.

### Where a setting's value comes from
Highest priority first: **environment variables** (compose) → **config server** (`config-repo/*.yml`) → **service's `application.yaml`**. This is why `localhost` appears in YAML but containers still connect correctly. `${GROQ_API_KEY}` in `config-repo` is resolved by the gateway from its own environment.

### 3.2 Creating an API key: `POST /admin/keys`

The `/admin/**` security chain (`SecurityConfig.java:30-48`) first requires a correct `X-Admin-Secret` header. Then `AdminController.generateKey` (`AdminController.java:35-66`) validates the body, returns 409 if the client name is taken, and:
1. 32 random bytes from `SecureRandom`, URL-safe Base64, prefixed `sk-`.
2. SHA-256 hashed, Base64 encoded (`ApiKeyHasher.java:11-19`).
3. Saves `clientName`, hash and `rateLimitCapacity` (default `ratelimit.capacity`, 5) to `api_keys`. A unique constraint on the name covers simultaneous requests.
4. Returns the raw key **once**. Only the hash is stored.

### 3.3 A chat request: `POST /v1/chat`

```mermaid
sequenceDiagram
    participant C as Client
    participant N as Nginx
    participant F as ApiKeyAuthFilter
    participant CC as ChatController
    participant R as Redis
    participant S as ChatServiceImpl
    participant O as Ollama
    participant G as Groq
    participant CT as Cost service
    participant DB as Postgres

    C->>N: POST /v1/chat with Bearer key
    N->>F: forward to one gateway
    F->>DB: find active key by SHA-256 hash
    alt header missing or key unknown
        F-->>C: 401
    end
    F->>CC: request attribute clientId = clientName
    CC->>CC: validate prompt (400 if invalid)
    CC->>R: run token_bucket.lua with this key's capacity
    alt no token left
        CC-->>C: 429 rate_limit_exceeded
    end
    CC->>S: handleChat
    S->>O: sendPrompt (breaker "ollama")
    alt Ollama throws, times out or breaker open
        S->>G: sendPrompt (breaker "groq")
    end
    S-)CT: POST /internal/usage (background thread)
    S-->>C: 200 response + providerUsed
    CT->>DB: INSERT usage_log
```

**Step by step**

1. **Nginx** picks a gateway round-robin.
2. **`ApiKeyAuthFilter`** (`:37-82`) runs in the second security chain, which handles everything except `/admin/**`. It skips `OPTIONS`. Otherwise it needs `Authorization: Bearer <key>`, hashes it and calls `findByHashedKeyAndActiveTrue`. On success it sets request attributes `clientId` and `rateLimitCapacity`, and puts an `Authentication` in the security context. If Postgres is unavailable, it passes the error to `GlobalExceptionHandler`, which returns 503.
3. **`SecurityConfig`** (`:50-66`), for this chain, is stateless, CSRF off, CORS for `localhost:5500`, and `permitAll()`. **The filter alone enforces auth**; Spring Security's authorization rules reject nothing.
4. **`ChatController.chat`** (`:26-40`) validates the body, then asks `RateLimiterService.allowRequest(clientId, capacity)`; `false` throws `RateLimitExceededException`, turned into 429 by `GlobalExceptionHandler`.
5. **`ChatServiceImpl.handleChat`** (`:34-54`) sorts the providers so `llm.provider.primary` comes first, then tries each in turn. Any exception moves to the next.
6. **Provider client** builds `{"model":..., "messages":[{"role":"user","content":prompt}]}` and returns `choices[0].message.content` with `usage.total_tokens`. Both providers speak the OpenAI-compatible format, which is why Groq reuses `OllamaChatResponse`.
7. **Usage log** (`CostTrackingClientImpl.java:24-51`) posts `clientId`, `provider`, `tokensEstimate` (null if the provider reported none) and `status` on a background thread. Failures are printed and swallowed.
8. Response: `{"response": "...", "providerUsed": "ollama"}`.

### 3.4 Failure behaviour

| Situation | Result |
|---|---|
| Missing or wrong admin secret | 401 `invalid_admin_secret` |
| No or malformed `Authorization` header | 401 `missing_api_key` |
| Unknown or inactive key | 401 `invalid_api_key` |
| Blank, missing or oversized field | 400 `invalid_request` |
| Client name already used | 409 `client_already_exists` |
| Bucket empty | 429 `rate_limit_exceeded` |
| Invalid JSON | 400 (Spring default) |
| Ollama fails or hangs (2 s connect, 25 s read timeout) | silent fallback to Groq |
| Both fail | usage logged as `none`/`failed`, then 503 `providers_unavailable` |
| Redis down | 503 `service_unavailable`, the limiter fails closed |
| Postgres down | 503 `service_unavailable` after about 5 s |
| Cost service down | request succeeds, record lost |

Every 503 carries `Retry-After: 15`.

---

## 4. Code tour and concepts

Paths below are under `<service>/src/main/java/com/ai/<service_package>/`.

### 4.1 Gateway classes

| Package | Class | Purpose |
|---|---|---|
| `controller` | `ChatController` | `/v1/chat`: rate check, then delegate |
| `controller` | `AdminController` | `/admin/keys` |
| `security` | `ApiKeyAuthFilter`, `AdminSecretFilter`, `SecurityConfig` | Client keys, admin secret, CORS, filter chains |
| `service` | `ChatService` / `impl/ChatServiceImpl` | Failover loop, usage logging |
| `service` | `RateLimiterService` / `impl/RateLimiterServiceImpl` | Thin wrapper over the Redis repository |
| `repository` | `RateLimiterRedisRepository` | Runs the Lua script |
| `repository` | `ApiKeyRepository` | JPA; one derived query |
| `client` | `LlmProviderClient` → `OllamaProviderClient`, `GroqProviderClient` | One implementation per provider |
| `client` | `CostTrackingClient` → `CostTrackingClientImpl` | Calls the cost service |
| `config` | `RedisConfig`, `RestTemplateConfig` | Beans; HTTP timeouts |
| `config` | `ManagementSecurityConfig` | Lets the healthcheck through without a key |
| `config` | `RejectedRequestPredicate` | Errors the breakers ignore |
| `model` | `ApiKey` (entity), `TokenBucket` | `TokenBucket` is **unused**: an in-memory limiter, apparently replaced by the Redis one |
| `payloads` | DTOs | Request and response shapes |
| `exception` | `RateLimitExceededException`, `ClientAlreadyExistsException`, `AllProvidersFailedException`, `GlobalExceptionHandler` | 400, 409, 429 and 503 responses |
| `util` | `ApiKeyHasher` | SHA-256 |

**Adding a provider:** implement `LlmProviderClient` and annotate it `@Component`. Spring injects every implementation into the `List` in `ChatServiceImpl`. Also add its config and breaker settings. The order of non-primary providers is not explicitly controlled.

### 4.2 Cost tracking service
`UsageController` → `UsageService` / `UsageServiceImpl` → `UsageLogRepository` → `UsageLog`.

`getUsageSummary` (`UsageServiceImpl.java:35-42`) loads **every row** for the client into memory to count them and list distinct providers.

### 4.3 HTTP API

| Method and path | Service | Auth | Body → Response |
|---|---|---|---|
| `POST /admin/keys` | gateway | `X-Admin-Secret` header | `{clientName, rateLimitCapacity?}` → `{apiKey, clientName}` |
| `POST /v1/chat` | gateway | Bearer key | `{prompt}` → `{response, providerUsed}` |
| `POST /internal/usage` | cost | **none** | `{clientId, provider, tokensEstimate, status}` → empty 200 |
| `GET /usage/{clientId}` | cost | **none** | → `{clientId, totalRequests, providersUsed}` |

`/usage` is not routed through Nginx; reach it on `:8082`.

### 4.4 Data

Both services use the **same database**, `cost_tracking`, with separate tables. Hibernate `ddl-auto: update` manages the schema.

```
api_keys  (id UUID PK, client_name UNIQUE, hashed_key UNIQUE, rate_limit_capacity, active, created_at)
usage_log (id UUID PK, client_id, provider, tokens_estimate, status, created_at)
```

- `usage_log.client_id` holds the **client name**, not a key id. There is no foreign key and no index on it.
- `client_name` is unique, because it identifies the rate-limit bucket and the usage history.
- Redis keys: `ratelimit:{clientName}:tokens` and `ratelimit:{clientName}:lastRefill` (the braces here are placeholders). No expiry.
- Postgres data is in the `postgres-data` volume and survives `docker compose down`; `down -v` deletes it.

### 4.5 Concepts

**Token bucket.** Each client has a bucket holding up to `capacity` tokens (set per key, default 5). Each request costs one. Tokens refill continuously at `refill-rate-per-second` (0.0167, about one per minute). This allows a burst of 5, then about 1 per minute.

**Why Lua** (`resources/script/token_bucket.lua`). Three gateways share the buckets. A read-then-write from Java would let two of them spend the same token. Redis runs a script atomically, so read, refill, consume and write happen as one step. Weak points:
- `now` comes from each gateway's clock, so clock skew distorts refill. Redis `TIME` would give one clock.
- No TTL, so idle buckets stay forever.
- The two keys have no shared hash tag, so the script would fail on Redis Cluster.

**Circuit breaker** (`config-repo/gateway-service.yml:17-29`). After at least 50% of the last 5 calls fail, the breaker *opens* and calls fail immediately for 15 s. Then it is *half-open* and lets 2 trial calls through to decide whether to close. An open breaker throws `CallNotPermittedException`, which the failover loop catches like any other error. Each gateway instance keeps **its own** breaker state. Status 400, 413 and 422 are ignored (`RejectedRequestPredicate`): the provider is healthy and only refused that request. `ProviderResilienceTest` proves the breaker opens.

**Spring AOP proxies.** `@CircuitBreaker` and `@Async` work by wrapping a bean in a proxy. Calls from another bean pass through it; a method calling its own class (`this.method()`) does not. That is why `@Async` is on `CostTrackingClientImpl.logUsage`, a separate bean; an earlier version called its own `@Async` method and was not asynchronous.

**Service discovery.** Services register their name and address with Eureka. `@LoadBalanced` makes a `RestTemplate` treat the host part of a URL as a service name and resolve it.

**Central configuration.** Config is fetched once at startup. There is no refresh mechanism, so restart services after editing `config-repo`.

---

## 5. What is implemented and what is not

| Feature | State | Notes |
|---|---|---|
| Chat endpoint | Done | Single prompt, no history, streaming or parameters |
| API key creation and authentication | Partial | No revoke, rotate, list or expiry. `active` can only be changed in the database |
| Distributed rate limiting | Done | Per-key capacity on shared state. Keys never expire; uses gateway clocks |
| Failover Ollama → Groq | Done | Tested with fake providers, not yet with live Groq |
| Circuit breaker | Done | Tested; see 4.5 |
| Usage tracking | Partial | Requests and real token counts are stored; the summary shows only requests and providers; no cost in money |
| Async logging | Done | No retry: records are lost if the cost service is down |
| Service discovery | Done | Used for one call |
| Central config | Done | |
| Load balancing | Done | Static upstream list |
| Containerisation | Done | Multi-stage builds, pinned images, healthchecks |
| Load test | Minimal | Accepts any 200 or 429, so it does **not** prove the limit is enforced correctly |
| Tests and CI | Done | Unit and integration tests, run by GitHub Actions on every push. The k6 script is still weak |
| Metrics, tracing, structured logs | Missing | Errors go to `System.err` |

**Leftovers:** `TokenBucket`; the one-argument `handleChat` overload (`ChatServiceImpl.java:30`); unused `org.apache.coyote.Response` import (`ChatController.java:9`); LLM env vars on the cost service (`docker-compose.yml:72-73`), which also forces it to require `GROQ_API_KEY`.

---

## 6. Evaluation

**What is good.** Clear layering; interfaces at the seams; adding a provider is easy; constructor injection; keys hashed and shown once; the atomic Lua limiter is the right design; gateways hold no session state; secrets for Groq come from the environment (no Groq key pattern found in git history).

| Area | Problems |
|---|---|
| **Scalability** | Instances are hard-coded in compose and Nginx. Blocking I/O: each slow LLM call holds a servlet thread. Single Redis, Postgres, Eureka and Config. Usage summary loads all rows |
| **Performance** | A database lookup on every request, with no cache. No connection pooling for outbound HTTP (default `RestTemplate`). `show-sql: true` |
| **Security** | One shared admin secret; cost service has no authentication (reachable from this machine only); Redis has no password inside the Docker network; old DB password in git history; no TLS; keys cannot be revoked through the API |
| **Reliability** | Usage records lost if the cost service is down; gateways race to create tables on first start; Nginx may keep a stale IP if a gateway container is recreated |
| **Maintainability** | No migrations; duplicated config in two YAML files; three identical gateway blocks in compose; mixed Java targets |
| **Code quality** | Two near-identical provider classes; `catch (Exception)` around failover; `System.err` instead of a logger; request attributes as untyped strings; DTOs could be records |

---

## 7. Improvements

**Complexity:** S = a few lines, M = a focused feature, L = a multi-part effort.

### P0: make it correct
Done (Steps 0 to 3 of `IMPROVEMENT_PLAN.md`).

### P1: make it trustworthy
Done: multi-stage Dockerfiles, private ports, passwords in `.env`, real token counts, 503 responses, unique client names, integration tests, and GitHub Actions. Remaining:

| Improvement | Size |
|---|---|
| Logger with request IDs instead of `System.err` | S |
| Flyway migrations; index `usage_log.client_id`; aggregate with SQL | M |
| Make the k6 script assert how many requests succeed | S |

### P2: make it operable
| Improvement | Size |
|---|---|
| Actuator + Micrometer + Prometheus + Grafana: latency, errors, breaker state, 429s | M |
| OpenTelemetry tracing across gateway and cost service | M |
| Cache key lookups (short TTL) with invalidation on revoke | M |
| Redis TTL, server-side time, hash tags | S |
| Virtual threads (`spring.threads.virtual.enabled`) to cope with slow LLM calls | S |
| Replace `RestTemplate` with `RestClient` and a pooled client | M |
| Durable usage events (Redis Streams or Kafka) with retries | L |

### P3: platform scale
| Improvement | Size |
|---|---|
| Kubernetes; consider dropping Eureka in favour of its service discovery | L |
| Managed or replicated Postgres and Redis | L |
| TLS and a secrets manager | M |

### Features that would make it stand out

| Feature | Why it matters | Size |
|---|---|---|
| **Streaming responses (SSE)** | Expected of any LLM API; shows you can handle long-lived requests and mid-stream failure | L |
| **OpenAI-compatible `/v1/chat/completions`** | Existing SDKs work by changing the base URL | M |
| **Token-based limits and budgets per key** | LLM cost follows tokens, not request counts; builds on your limiter | M |
| **Cost calculation and usage dashboard** | Makes "cost tracking" true and gives a visible demo | M |
| **Config-driven providers and model routing** | New providers without new classes; route by model, cost or latency | M |
| **Response caching**, exact-match first, then semantic (Redis vector search or pgvector) | Cuts cost and latency; a strong talking point. Semantic caching needs a similarity threshold to avoid wrong answers | M then L |
| **Key management API** (list, revoke, rotate, expire) | Basic requirement for real use | M |
| **Guardrails** (PII redaction, prompt size limits) | Common reason companies put a gateway in front of LLMs | M |

---

## 8. Roadmap to production

| Phase | Goal | Work | Done when |
|---|---|---|---|
| **0. Restore** (done) | It builds and runs | Import fix, Docker builds, `.env`, `demo.sh` | A clean clone can run the demo |
| **1. Correctness** (done) | It behaves as described | P0 items | Admin locked, per-key limits work, logging off the request path |
| **2. Safety net** (partly done) | Change with confidence | Done: tests, CI, multi-stage builds. Left: Flyway | CI fails on a broken build |
| **3. Visibility** | Know what it is doing | Metrics, tracing, logs, dashboards | A failover is visible on a dashboard |
| **4. Product** | Useful to others | Token budgets, OpenAI-compatible API, streaming, key management | An existing SDK can use the gateway |
| **5. Production** | Survive failures and load | Kubernetes, HA data stores, TLS, secrets, real load tests | Killing any one instance loses no requests |

Do phases 0–2 before adding features.

---

## 9. Getting back up to speed

### Run it

```bash
cp .env.example .env          # then set GROQ_API_KEY, ADMIN_SECRET and POSTGRES_PASSWORD
ollama pull llama3.2:1b       # Ollama must be running on the host
docker compose up --build     # builds the jars too
```

Then:
```bash
curl -X POST http://localhost/admin/keys -H "X-Admin-Secret: <your-admin-secret>" \
  -H "Content-Type: application/json" -d '{"clientName":"me"}'
curl -X POST http://localhost/v1/chat -H "Content-Type: application/json" \
  -H "Authorization: Bearer <key>" -d '{"prompt":"say hello"}'
curl http://localhost:8082/usage/me
```

Run a service's tests with `./mvnw test` in its folder. The gateway and cost service tests need Docker running.

**To test failover**, change `LLM_PROVIDER_OLLAMA_BASE_URL` for all three gateways in `docker-compose.yml` to an unused port, then run `docker compose up -d`.

**Running a service outside Docker** needs overrides, because `config-server` as a hostname only resolves inside the compose network (for example `SPRING_CONFIG_IMPORT=configserver:http://localhost:8888`).

### Suggested reading order
1. `docker-compose.yml`: the whole system on one page
2. `config-repo/gateway-service.yml`: the knobs
3. `ChatController` → `ChatServiceImpl` → `OllamaProviderClient`: the main path
4. `ApiKeyAuthFilter`, `SecurityConfig`, `AdminController`, `ApiKeyHasher`: identity
5. `RateLimiterRedisRepository` + `token_bucket.lua`: the most interesting code
6. `CostTrackingClientImpl` → `UsageController` → `UsageServiceImpl`

### Exercises to check your understanding
- Explain why moving `@Async` to another bean made it work. `AsyncUsageLoggingTest` shows how to prove it.
- Trace how the value gets from `api_keys` to the Lua script.
- Send `{}` to `/v1/chat` five times and explain why the breakers do not move.
