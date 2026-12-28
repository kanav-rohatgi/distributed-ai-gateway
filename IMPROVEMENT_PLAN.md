# Improvement plan: what to fix before adding features

## Context
You now understand the project and want to know what you got wrong or missed, from a production point of view. This is that list, as a step-by-step plan. **No code changes now.** Each step gets implemented only when you ask.

**What you did well, keep it:** layered code, a provider interface, hashed keys shown once, an atomic Lua rate limiter, fallback between providers.

Paths are relative to `gateway-service/src/main/java/com/ai/gateway_service/` unless they start with a top-level folder.

## Step 0: Make the repo build and run from a clean clone
| Mistake / gap | Why it matters | Fix |
|---|---|---|
| `SecurityConfig` import fix is uncommitted | The last commit does not compile | Commit it. Lesson: build before you commit |
| Dockerfiles copy a jar you built by hand | Docker can silently run old code | Multi-stage Dockerfiles that run Maven, plus `.dockerignore` |
| `.env.example` missing | Nobody knows which variables to set | Add it |
| `demo.sh` rewrites itself | The demo does not run | Remove the `cat > demo.sh << 'EOF'` wrapper and the last two lines |
| `.idea/` and `.DS_Store` are committed, though ignored | Noise and personal editor settings in the repo | `git rm --cached` |

**Done when:** a fresh clone runs with `docker compose up --build`.

## Step 1: Close the security holes
| Mistake / gap | Why it matters | Fix |
|---|---|---|
| `/admin/keys` needs no authentication (`security/ApiKeyAuthFilter.java`) | Anyone can create unlimited keys and spend your Groq quota | Require an admin secret from an env var |
| Postgres, Redis, Eureka, Config Server and cost service are published to the host (`docker-compose.yml`) | Anyone on your network can read or change data; Redis has no password | Remove those `ports`; bind what you need for debugging to `127.0.0.1` |
| DB password committed (`config-repo/*.yml`, compose) | It stays in git history | Move to `.env`, use a new password |

**Done when:** creating a key without the admin secret returns 401.

## Step 2: Fix behaviour that is wrong
| Mistake / gap | Why it matters | Fix |
|---|---|---|
| No input validation (`payloads/`, controllers) | `{}` should be a 400; instead it probably counts against both circuit breakers | `spring-boot-starter-validation`, `@Valid`, `@NotBlank`, a prompt size limit |
| Per-key `rateLimitCapacity` is ignored (`repository/RateLimiterRedisRepository.java`) | A stored setting does nothing | Pass the request attribute the filter already sets through to `tryConsume` |
| `clientName` is not unique (`model/ApiKey.java`) | Two clients share one limit and one usage history | Make it unique, reject duplicates with 409 |
| `@Async` is bypassed (`service/impl/ChatServiceImpl.java`) | Users wait for usage logging | Put `@Async` on `CostTrackingClientImpl.logUsage`, a separate bean |
| `tokensEstimate` is always 0 (`client/impl/`) | "Cost tracking" tracks no cost | Read the provider's `usage` field |

**Done when:** each row has a test that failed before the fix and passes after.

## Step 3: Survive failures
| Mistake / gap | Why it matters | Fix |
|---|---|---|
| No timeouts (`config/RestTemplateConfig.java`) | A hung provider hangs requests, and fallback never starts | Connect and read timeouts; align Nginx `proxy_read_timeout`. **Most important item here** |
| Breakers count every error, including a provider's 400 | One client's bad requests can block everyone | Ignore bad-request errors; still count timeouts, 5xx and 429 |
| All failures become a generic 500 (`exception/GlobalExceptionHandler.java`) | Clients cannot tell "retry later" from a bug | Return 503 with a clear error body |
| No gateway healthchecks; Nginx starts early | 502s at startup | Actuator plus compose healthchecks (also gives Config Server a real check) |
| `latest` images, no database volume | Builds change under you; do not expect data to survive `down` | Pin versions, add a named volume |

**Done when:** with Ollama pointed at a dead or hanging address, requests still succeed through Groq within the timeout.

## Step 4: Tests and CI
Only empty `contextLoads` tests exist. The k6 script accepts 200 or 429, so it cannot show the limit is correct.
- Unit tests: failover order, auth filter.
- Integration tests with Testcontainers: the Lua limiter, key creation to chat; WireMock as a fake provider.
- k6: assert how many requests succeed.
- GitHub Actions to build and test every push.

Write the Step 2 tests as you go; this step fills the gaps and automates them.

## Step 5: See what is happening
- Replace `System.err` with a logger and add a request ID across both services.
- Metrics with Micrometer, Prometheus and Grafana.
- Turn off `show-sql`.

## Step 6: Data hygiene
- Flyway instead of `ddl-auto: update`.
- Index `usage_log.client_id`; count in SQL instead of loading every row.
- Expiry on Redis rate-limit keys, and use Redis time in the Lua script.
- Revoke and expire API keys.

## Know about these, but defer them
TLS, a secrets manager, Kubernetes, replicated Postgres and Redis, Kafka, distributed tracing, running containers as non-root. They matter for a real deployment; in an interview, being able to explain why is enough for now.

## Order
Steps 0 to 3 before any new feature, one small commit per row. Steps 4 to 6 make the project stand out as much as new features would.

## Verification
The findings come from reading the code, plus compiling the gateway sources. The Docker stack has not been run, so runtime behaviour (the breaker, `@Async`, the `{}` case) should be reproduced before it is fixed.
