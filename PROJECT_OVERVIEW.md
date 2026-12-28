# Distributed AI Gateway: Project Overview

Written from the code at commit `9f636e8`. Where this disagrees with `README.md`, this document describes what the code does.

**Evidence labels:** *Checked* means confirmed by compiling or inspecting built artifacts. *Inferred* means it follows from the code and framework behaviour but has not been observed running. The Docker stack was **not** started. Anything unlabelled was read directly from the source.

---

## 0. Read this first

| # | Finding | Where | Evidence |
|---|---|---|---|
| 1 | **The committed `gateway-service` does not compile** (`9f636e8`): `List.of` without `import java.util.List;`. Your working tree now has the import and compiles, but it is **not committed**. | `gateway-service/.../security/SecurityConfig.java` | Checked |
| 2 | **Docker would run an old gateway.** The Dockerfiles copy `target/*.jar`; the jars there were built 14 Aug, before the last commit (16 Aug, which added CORS). | `gateway-service/Dockerfile:3` | Checked |
| 3 | **Usage logging is not asynchronous.** `logUsageAsync` is called from its own class, so the `@Async` proxy is bypassed and the client waits for the cost service. | `ChatServiceImpl.java:44,55` | Inferred |
| 4 | **Per-key rate limits are ignored.** Every client gets the global `ratelimit.capacity`. | `RateLimiterRedisRepository.java:15,34` | Read |
| 5 | **Anyone can mint API keys.** `/admin/**` has no auth and Nginx forwards it. | `ApiKeyAuthFilter.java:39`, `nginx/nginx.conf:11` | Read |
| 6 | **A request without `prompt` probably trips both circuit breakers.** `Map.of` rejects null inside the breaker-wrapped method. | `OllamaProviderClient.java:40`, `GroqProviderClient.java:43` | Inferred |
| 7 | **`demo.sh` does not run the demo.** It is wrapped in `cat > demo.sh << 'EOF'`, so running it rewrites the file itself. | `demo.sh:1,79` | Read |
| 8 | **The documented failover test has no effect.** A compose env var overrides the Ollama URL you are told to edit. | `docker-compose.yml:91,115,139` | Inferred |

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
| `nginx/` | 80 | Load balancer in front of the gateways | 17 lines |
| `load-test/` | | k6 script | 15 lines |

Also: Redis (6379) and PostgreSQL (5432), both stock images.

There is **no parent POM**. Each service is an independent Maven project with its own wrapper (`./mvnw`).

### Tech stack

| Area | Used |
|---|---|
| Language | Java. `gateway-service` compiles for 17, the other three for 21. All run on a Java 21 JRE image |
| Framework | Spring Boot 4.1.0, Spring Cloud 2025.1.2 |
| Web | Spring MVC (servlet, blocking), `RestTemplate` |
| Security | Spring Security + a custom filter |
| Data | Spring Data JPA/Hibernate, PostgreSQL, Spring Data Redis, one Lua script |
| Resilience | Resilience4j circuit breaker (annotation style) |
| Infrastructure | Eureka, Config Server (native/file backend), Nginx, Docker Compose |
| Testing | One empty `contextLoads` test per service; k6 |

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
    GW -->|"POST /internal/usage (blocking)"| Cost[cost-tracking-service]
    Cost -->|JDBC: usage_log| PG

    Client -.->|":8082 also published, no auth"| Cost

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
| Gateway → cost service | HTTP, `http://cost-tracking-service/internal/usage` | **Eureka**, via the `@LoadBalanced` `RestTemplate` (`RestTemplateConfig.java:16-20`) |
| Gateway → Ollama / Groq | HTTP / HTTPS | URL from config, plain `RestTemplate` |
| Gateway → Redis | Redis protocol | `SPRING_DATA_REDIS_HOST=redis` |
| Gateway, cost → Postgres | JDBC | `SPRING_DATASOURCE_URL` env var |
| Gateway, cost → config server | HTTP | fixed `http://config-server:8888` |
| Services → Eureka | HTTP | `EUREKA_CLIENT_SERVICEURL_DEFAULTZONE` env var |

The only call that actually **uses** service discovery is gateway → cost service.

### Differences from the README diagram
- There is no separate "Circuit Breaker + Router" component. Routing is a `for` loop in `ChatServiceImpl`; breakers are annotations on the two provider classes.
- The usage log is drawn as async; it is effectively synchronous (finding 3).
- The gateway also talks to Postgres, to look up API keys.

---

## 3. End-to-end execution flow

### 3.1 Startup (`docker compose up`)

Prerequisite that is easy to forget: **build the four jars first**. No Dockerfile runs Maven.

1. **Redis** and **Postgres** start. Postgres is health-checked with `pg_isready`.
2. **eureka-server** starts; healthy when `/actuator/health` answers.
3. **config-server** starts after Eureka. It reads `/config-repo` (mounted volume; the env var at `docker-compose.yml:48` overrides the hard-coded Mac path in its `application.yaml:11`).
4. **cost-tracking-service** starts after Postgres, Eureka and Config are healthy. It fetches config, Hibernate creates or updates `usage_log`, and it registers with Eureka.
5. **gateway-1/2/3** start. Each one:
   1. Reads its own `application.yaml` (name, port).
   2. Imports config from the config server (`fail-fast`; containers restart on failure).
   3. Spring builds the beans: two `RestTemplate`s, `RedisTemplate`, the Lua script (`RedisConfig.java:23-29`), the two provider clients, services, controllers, security chain.
   4. Hibernate creates or updates `api_keys`.
   5. `@EnableAsync` is turned on (`GatewayServiceApplication.java:8`); registers with Eureka.
6. **Nginx** starts. It only waits for the gateway containers to exist, not to be ready, so early requests can return 502.

*Inferred:* the config server has no Actuator dependency (checked in its jar), so its healthcheck on `/actuator/health` is most likely answered by the config endpoint `/{application}/{profile}` (application "actuator", profile "health"). It passes by accident. Adding Actuator would make it a real health check.

### Where a setting's value comes from
Highest priority first: **environment variables** (compose) → **config server** (`config-repo/*.yml`) → **service's `application.yaml`**. This is why `localhost` appears in YAML but containers still connect correctly. `${GROQ_API_KEY}` in `config-repo` is resolved by the gateway from its own environment.

### 3.2 Creating an API key: `POST /admin/keys`

`AdminController.generateKey` (`AdminController.java:28-46`):
1. 32 random bytes from `SecureRandom`, URL-safe Base64, prefixed `sk-`.
2. SHA-256 hashed, Base64 encoded (`ApiKeyHasher.java:11-19`).
3. Saves `clientName`, hash and `rateLimitCapacity` (default 5) to `api_keys`.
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
    CC->>R: run token_bucket.lua
    alt no token left
        CC-->>C: 429 rate_limit_exceeded
    end
    CC->>S: handleChat
    S->>O: sendPrompt (breaker "ollama")
    alt Ollama throws or breaker open
        S->>G: sendPrompt (breaker "groq")
    end
    S->>CT: POST /internal/usage (waits)
    CT->>DB: INSERT usage_log
    S-->>C: 200 response + providerUsed
```

**Step by step**

1. **Nginx** picks a gateway round-robin.
2. **`ApiKeyAuthFilter`** (`:31-74`) runs inside the Spring Security chain. It skips `OPTIONS` and `/admin`. Otherwise it needs `Authorization: Bearer <key>`, hashes it and calls `findByHashedKeyAndActiveTrue`. On success it sets request attributes `clientId` and `rateLimitCapacity`, and puts an `Authentication` in the security context.
3. **`SecurityConfig`** (`:26-35`) is stateless, CSRF off, CORS for `localhost:5500`, and `permitAll()`. **The filter alone enforces auth**; Spring Security's authorization rules reject nothing.
4. **`ChatController.chat`** (`:25-38`) asks `RateLimiterService.allowRequest(clientId)`; `false` throws `RateLimitExceededException`, turned into 429 by `GlobalExceptionHandler`.
5. **`ChatServiceImpl.handleChat`** (`:34-53`) sorts the providers so `llm.provider.primary` comes first, then tries each in turn. Any exception moves to the next.
6. **Provider client** builds `{"model":..., "messages":[{"role":"user","content":prompt}]}` and returns `choices[0].message.content`. Both providers speak the OpenAI-compatible format, which is why Groq reuses `OllamaChatResponse`.
7. **Usage log** (`CostTrackingClientImpl.java:22-42`) posts `clientId`, `provider`, `tokensEstimate: 0`, `status`. Failures are printed and swallowed.
8. Response: `{"response": "...", "providerUsed": "ollama"}`.

### 3.4 Failure behaviour

| Situation | Result |
|---|---|
| No or malformed header | 401 `missing_api_key` |
| Unknown or inactive key | 401 `invalid_api_key` |
| Bucket empty | 429 `rate_limit_exceeded` |
| Invalid JSON | 400 (Spring default) |
| Ollama fails | silent fallback to Groq |
| Both fail | usage logged as `none`/`failed`, then 500 (Spring default) |
| Redis down | 500, the limiter fails closed |
| Postgres down | 500 at authentication |
| Cost service down | request succeeds, record lost |
| Provider hangs | request hangs: **no timeouts are configured**. Nginx's default 60 s read timeout returns 504 to the client while the gateway keeps waiting |

---

## 4. Code tour and concepts

Paths below are under `<service>/src/main/java/com/ai/<service_package>/`.

### 4.1 Gateway classes

| Package | Class | Purpose |
|---|---|---|
| `controller` | `ChatController` | `/v1/chat`: rate check, then delegate |
| `controller` | `AdminController` | `/admin/keys` |
| `security` | `ApiKeyAuthFilter`, `SecurityConfig` | Authentication, CORS, filter chain |
| `service` | `ChatService` / `impl/ChatServiceImpl` | Failover loop, usage logging |
| `service` | `RateLimiterService` / `impl/RateLimiterServiceImpl` | Thin wrapper over the Redis repository |
| `repository` | `RateLimiterRedisRepository` | Runs the Lua script |
| `repository` | `ApiKeyRepository` | JPA; one derived query |
| `client` | `LlmProviderClient` → `OllamaProviderClient`, `GroqProviderClient` | One implementation per provider |
| `client` | `CostTrackingClient` → `CostTrackingClientImpl` | Calls the cost service |
| `config` | `RedisConfig`, `RestTemplateConfig` | Beans |
| `model` | `ApiKey` (entity), `TokenBucket` | `TokenBucket` is **unused**: an in-memory limiter, apparently replaced by the Redis one |
| `payloads` | DTOs | Request and response shapes |
| `exception` | `RateLimitExceededException`, `GlobalExceptionHandler` | 429 mapping |
| `util` | `ApiKeyHasher` | SHA-256 |

**Adding a provider:** implement `LlmProviderClient` and annotate it `@Component`. Spring injects every implementation into the `List` in `ChatServiceImpl`. Also add its config and breaker settings. The order of non-primary providers is not explicitly controlled.

### 4.2 Cost tracking service
`UsageController` → `UsageService` / `UsageServiceImpl` → `UsageLogRepository` → `UsageLog`.

`getUsageSummary` (`UsageServiceImpl.java:35-42`) loads **every row** for the client into memory to count them and list distinct providers.

### 4.3 HTTP API

| Method and path | Service | Auth | Body → Response |
|---|---|---|---|
| `POST /admin/keys` | gateway | **none** | `{clientName, rateLimitCapacity?}` → `{apiKey, clientName}` |
| `POST /v1/chat` | gateway | Bearer key | `{prompt}` → `{response, providerUsed}` |
| `POST /internal/usage` | cost | **none** | `{clientId, provider, tokensEstimate, status}` → empty 200 |
| `GET /usage/{clientId}` | cost | **none** | → `{clientId, totalRequests, providersUsed}` |

`/usage` is not routed through Nginx; reach it on `:8082`.

### 4.4 Data

Both services use the **same database**, `cost_tracking`, with separate tables. Hibernate `ddl-auto: update` manages the schema.

```
api_keys  (id UUID PK, client_name, hashed_key UNIQUE, rate_limit_capacity, active, created_at)
usage_log (id UUID PK, client_id, provider, tokens_estimate, status, created_at)
```

- `usage_log.client_id` holds the **client name**, not a key id. There is no foreign key and no index on it.
- `client_name` is not unique, so two keys with the same name share a rate-limit bucket and usage history.
- Redis keys: `ratelimit:{clientName}:tokens` and `ratelimit:{clientName}:lastRefill` (the braces here are placeholders). No expiry.
- Compose declares no named volume for Postgres, so do not expect data to survive `docker compose down`.

### 4.5 Concepts

**Token bucket.** Each client has a bucket holding up to `capacity` tokens (5). Each request costs one. Tokens refill continuously at `refill-rate-per-second` (0.0167, about one per minute). This allows a burst of 5, then about 1 per minute.

**Why Lua** (`resources/script/token_bucket.lua`). Three gateways share the buckets. A read-then-write from Java would let two of them spend the same token. Redis runs a script atomically, so read, refill, consume and write happen as one step. Weak points:
- `now` comes from each gateway's clock, so clock skew distorts refill. Redis `TIME` would give one clock.
- No TTL, so idle buckets stay forever.
- The two keys have no shared hash tag, so the script would fail on Redis Cluster.

**Circuit breaker** (`config-repo/gateway-service.yml:17-29`). After at least 50% of the last 5 calls fail, the breaker *opens* and calls fail immediately for 15 s. Then it is *half-open* and lets 2 trial calls through to decide whether to close. An open breaker throws `CallNotPermittedException`, which the failover loop catches like any other error. Each gateway instance keeps **its own** breaker state.

*Inferred:* the gateway packages `resilience4j-spring-boot3` (checked) on Spring Boot 4. Confirm at runtime that the breaker really opens.

**Spring AOP proxies.** `@CircuitBreaker` and `@Async` work by wrapping a bean in a proxy. Calls from another bean pass through it; a method calling its own class (`this.method()`) does not. That is why the breakers can work while `@Async` does not. The fix is to move the logging method into a separate bean, or put `@Async` on `CostTrackingClientImpl.logUsage`.

**Service discovery.** Services register their name and address with Eureka. `@LoadBalanced` makes a `RestTemplate` treat the host part of a URL as a service name and resolve it.

**Central configuration.** Config is fetched once at startup. There is no refresh mechanism, so restart services after editing `config-repo`.

---

## 5. What is implemented and what is not

| Feature | State | Notes |
|---|---|---|
| Chat endpoint | Done | Single prompt, no history, streaming or parameters |
| API key creation and authentication | Partial | No revoke, rotate, list or expiry. `active` can only be changed in the database |
| Distributed rate limiting | Partial | Works on shared state; per-key capacity unused |
| Failover Ollama → Groq | Done | Not observed running here |
| Circuit breaker | Done, unverified | See 4.5 |
| Usage tracking | Partial | Request counting only; `tokensEstimate` is always 0; no cost calculation |
| Async logging | Not working | Finding 3 |
| Service discovery | Done | Used for one call |
| Central config | Done | |
| Load balancing | Done | Static upstream list |
| Containerisation | Partial | Manual jar build required; `.env.example` referenced by README is missing |
| Load test | Minimal | Accepts any 200 or 429, so it does **not** prove the limit is enforced correctly |
| Tests | Missing | Only `contextLoads`, which needs the live infrastructure |
| Metrics, tracing, structured logs | Missing | Errors go to `System.err` |

**Leftovers:** `TokenBucket`; the one-argument `handleChat` overload (`ChatServiceImpl.java:29`); unused `org.apache.coyote.Response` import (`ChatController.java:9`); LLM env vars on the cost service (`docker-compose.yml:70-71`), which also forces it to require `GROQ_API_KEY`.

---

## 6. Evaluation

**What is good.** Clear layering; interfaces at the seams; adding a provider is easy; constructor injection; keys hashed and shown once; the atomic Lua limiter is the right design; gateways hold no session state; secrets for Groq come from the environment (no Groq key pattern found in git history).

| Area | Problems |
|---|---|
| **Scalability** | Instances are hard-coded in compose and Nginx. Blocking I/O: each slow LLM call holds a servlet thread. Single Redis, Postgres, Eureka and Config. Usage summary loads all rows |
| **Performance** | A database lookup on every request, with no cache. Logging adds latency to every response. No connection pooling for outbound HTTP (default `RestTemplate`). `show-sql: true` |
| **Security** | Open `/admin/keys`; open cost service on :8082 (read or forge usage); Postgres, Redis and Eureka published to the host, Redis without a password; DB password committed (`config-repo/*.yml:5,35`, `docker-compose.yml:13`); no TLS; no input validation or prompt size limit |
| **Reliability** | No timeouts; bad input can open breakers; lost usage records; breaker-open and provider errors all become a generic 500; no gateway healthchecks; `latest` image tags; Nginx may keep a stale IP if a gateway container is recreated |
| **Maintainability** | No tests, CI or migrations; duplicated config in two YAML files; three identical gateway blocks in compose; mixed Java targets |
| **Code quality** | Two near-identical provider classes; `catch (Exception)` around failover; `System.err` instead of a logger; request attributes as untyped strings; DTOs could be records |

---

## 7. Improvements

**Complexity:** S = a few lines, M = a focused feature, L = a multi-part effort.

### P0: make it correct
| Improvement | Size |
|---|---|
| Commit the `SecurityConfig` import fix and rebuild the jars | S |
| Protect `/admin/**` (admin secret or role) and stop routing it publicly | S–M |
| Validate `prompt` and `clientName` (`spring-boot-starter-validation`), return 400 | S |
| Add connect and read timeouts to outbound calls; align Nginx timeout | S |
| Move async logging to a separate bean | S |
| Pass the key's capacity into `tryConsume` | S |
| Fix `demo.sh`; add `.env.example`; correct the README failover steps | S |

### P1: make it trustworthy
| Improvement | Size |
|---|---|
| Tests: unit (failover, filter), integration with Testcontainers (Redis, Postgres), WireMock for providers | M |
| GitHub Actions: build and test every push | S |
| Multi-stage Dockerfiles so images are built from source | S |
| Stop publishing internal ports; move passwords to env/secrets | S |
| Record real token counts from the provider's `usage` field | S |
| Logger with request IDs; meaningful error responses (502/503) | S |
| Flyway migrations; index `usage_log.client_id`; aggregate with SQL | M |
| Unique client identity (use a client id, not the name) | M |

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
| **0. Restore** | It builds and runs | Commit the import fix, rebuild, `.env`, `demo.sh` | A clean clone can run the demo |
| **1. Correctness** | It behaves as described | Remaining P0 items | Admin locked, per-key limits work, logging off the request path |
| **2. Safety net** | Change with confidence | Tests, CI, multi-stage builds, Flyway | CI fails on a broken build |
| **3. Visibility** | Know what it is doing | Metrics, tracing, logs, dashboards | A failover is visible on a dashboard |
| **4. Product** | Useful to others | Token budgets, OpenAI-compatible API, streaming, key management | An existing SDK can use the gateway |
| **5. Production** | Survive failures and load | Kubernetes, HA data stores, TLS, secrets, real load tests | Killing any one instance loses no requests |

Do phases 0–2 before adding features.

---

## 9. Getting back up to speed

### Run it
These commands are derived from the repo and have not been run here. Maven will download dependencies if they are not cached. Finding 1 is fixed in your working tree; commit it.

```bash
# from the repo root: build the four jars (tests need live infrastructure, so skip them)
for s in eureka-server config-server cost-tracking-service gateway-service; do
  (cd $s && ./mvnw clean package -DskipTests)
done

echo "GROQ_API_KEY=your-key" > .env        # .env is git-ignored
ollama pull llama3.2:1b                    # Ollama must be running on the host
docker compose up --build
```

Then:
```bash
curl -X POST http://localhost/admin/keys -H "Content-Type: application/json" \
  -d '{"clientName":"me"}'
curl -X POST http://localhost/v1/chat -H "Content-Type: application/json" \
  -H "Authorization: Bearer <key>" -d '{"prompt":"say hello"}'
curl http://localhost:8082/usage/me
```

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
- Move usage logging to a separate bean and prove, with logs showing thread names, that it is async.
- Make per-key capacity work. Trace how the value gets from `api_keys` to the Lua script.
- Send `{}` to `/v1/chat` five times and watch what the breakers do.
