# Interview Walkthrough: Distributed AI Gateway

The project in execution order, with the real code and what each part does. Updated after Steps 0 to 3 of `IMPROVEMENT_PLAN.md`; code and line numbers match the current files.

⚠️ marks a known weakness. Know these before an interview. The Docker stack has been run end to end with Ollama; fallback to Groq has been tested against fake providers, not yet the real service.

**Contents:** 1 Pitch · 2 Startup · 3 Creating a key · 4 A chat request · 5 Usage tracking · 6 Failures · 7 Supporting files · 8 Interview questions · 9 Cheat sheet

Short names: `G/` = `gateway-service/src/main/java/com/ai/gateway_service/`, `C/` = `cost-tracking-service/src/main/java/com/ai/cost_tracking_service/`.

---

## 1. The project in 60 seconds

> "It's an LLM gateway built as Spring Boot microservices. Clients send a prompt to one endpoint with an API key. Nginx spreads requests across three gateway instances. Each one checks the key against a SHA-256 hash in Postgres, then applies a token-bucket rate limit stored in Redis, using a Lua script so the three instances can't spend the same token twice. It calls a local Ollama model first and falls back to Groq if that fails, with timeouts and a Resilience4j circuit breaker on each. Usage is logged in the background to a separate cost-tracking service found through Eureka, and configuration comes from a Spring Cloud Config Server."

Words to define if asked:
- **Gateway:** one front door that applies common rules (auth, limits, routing) before calling something else.
- **Bean:** an object that Spring creates and manages.
- **Dependency injection:** Spring passes a bean's collaborators into its constructor, so classes never call `new` on them.

---

## 2. Startup

There are two kinds of entry point: `docker compose up` starts the system, and each Java service starts at its `main` method.

### 2.1 `docker-compose.yml`: the real starting point

**`docker-compose.yml`**
```yaml
  1  services:
  2    redis:
  3      image: redis:8.10.0
  4      networks:
  5        - gateway-net
  6
  7    postgres:
  8      image: postgres:18.4
  9      environment:
 10        POSTGRES_USER: ${POSTGRES_USER:-postgres}
 11        POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is not set}
 12        POSTGRES_DB: cost_tracking
 13      volumes:
 14        # Postgres 18 images keep their data in a version folder under this path
 15        - postgres-data:/var/lib/postgresql
 16      healthcheck:
 17        # $$ passes the variable to the container shell instead of expanding it here
 18        test: ["CMD-SHELL", "pg_isready -U $$POSTGRES_USER -d $$POSTGRES_DB"]
 19        interval: 5s
 20        timeout: 5s
 21        retries: 10
 22      networks:
 23        - gateway-net
```

- **1** `services:` each entry becomes one container.
- **2-5** Redis from a **pinned** version, so builds do not change under you. No `ports`, so only containers on `gateway-net` can reach it. They find each other by service name.
- **7-12** Postgres. These variables create the user, password and the `cost_tracking` database on first start. The password comes from `.env`; `${VAR:?message}` stops compose if it is missing.
- **13-15** A named volume, so data survives `docker compose down` (`down -v` deletes it).
- **16-21** Healthcheck: `pg_isready` every 5 s, up to 10 tries. Others can wait for "healthy", not just "started".

**`docker-compose.yml`**
```yaml
 25    eureka-server:
 26      build: ./eureka-server
 27      ports:
 28        # dashboard, reachable from this machine only
 29        - "127.0.0.1:8761:8761"
 30      healthcheck:
 31        test: ["CMD", "wget", "--spider", "-q", "http://localhost:8761/actuator/health"]
 32        interval: 5s
 33        timeout: 5s
 34        retries: 15
 35        start_period: 120s
 36      networks:
 37        - gateway-net
 38
 39    config-server:
 40      build:
 41        context: .
 42        dockerfile: config-server/Dockerfile
 43      restart: on-failure
 44      volumes:
 45        - ./config-repo:/config-repo:ro
 46      environment:
 47        SPRING_CLOUD_CONFIG_SERVER_NATIVE_SEARCH_LOCATIONS: file:///config-repo
 48        EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://eureka-server:8761/eureka
 49      healthcheck:
 50        test: ["CMD", "wget", "--spider", "-q", "http://localhost:8888/actuator/health"]
 51        interval: 5s
 52        timeout: 5s
 53        retries: 15
 54        start_period: 120s
 55      depends_on:
 56        eureka-server:
 57          condition: service_healthy
 58      networks:
 59        - gateway-net
```

- **27-29** The Eureka dashboard. `127.0.0.1:` means only this machine can open it, not your network.
- **30-35** Healthy once `/actuator/health` answers. Failures in the first 120 s do not count, because a JVM starts slowly.
- **39-42** Config Server builds with the **repo root** as context, because its image also copies `config-repo/`.
- **43** `restart: on-failure` restarts it if it crashes.
- **44-45** Mounts `config-repo` read-only, so YAML edits need a restart but no rebuild.
- **47** Env var overriding the hard-coded Mac path in its `application.yaml`.
- **48** Tells it where Eureka is. Inside Docker, `localhost` means the container itself.
- **55-57** Starts only after Eureka is healthy.

**`docker-compose.yml`**
```yaml
 61    cost-tracking-service:
 62      build: ./cost-tracking-service
 63      restart: on-failure
 64      ports:
 65        # used by demo.sh, reachable from this machine only
 66        - "127.0.0.1:8082:8082"
 67      environment:
 68        SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/cost_tracking
 69        SPRING_DATASOURCE_USERNAME: ${POSTGRES_USER:-postgres}
 70        SPRING_DATASOURCE_PASSWORD: ${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is not set}
 71        EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://eureka-server:8761/eureka
 72        LLM_PROVIDER_OLLAMA_BASE_URL: http://host.docker.internal:11434/v1/chat/completions
 73        GROQ_API_KEY: ${GROQ_API_KEY:?GROQ_API_KEY is not set}
 74      depends_on:
 75        postgres:
 76          condition: service_healthy
 77        eureka-server:
 78          condition: service_healthy
 79        config-server:
 80          condition: service_healthy
 81      networks:
 82        - gateway-net
 83
 84    gateway-1:
 85      build: ./gateway-service
 86      restart: on-failure
 87      environment:
 88        SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/cost_tracking
 89        SPRING_DATASOURCE_USERNAME: ${POSTGRES_USER:-postgres}
 90        SPRING_DATASOURCE_PASSWORD: ${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is not set}
 91        SPRING_DATA_REDIS_HOST: redis
 92        SPRING_DATA_REDIS_PORT: 6379
 93        EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://eureka-server:8761/eureka
 94        GROQ_API_KEY: ${GROQ_API_KEY:?GROQ_API_KEY is not set}
 95        ADMIN_SECRET: ${ADMIN_SECRET:?ADMIN_SECRET is not set}
 96        LLM_PROVIDER_OLLAMA_BASE_URL: http://host.docker.internal:11434/v1/chat/completions
 97      depends_on:
 98        redis:
 99          condition: service_started
100        postgres:
101          condition: service_healthy
102        eureka-server:
103          condition: service_healthy
104        config-server:
105          condition: service_healthy
106        cost-tracking-service:
107          condition: service_started
108      healthcheck:
109        test: ["CMD", "wget", "--spider", "-q", "http://localhost:9081/actuator/health"]
110        interval: 5s
111        timeout: 5s
112        retries: 15
113        start_period: 120s
114      networks:
115        - gateway-net
```

- **64-66** Cost service, published to this machine only. ⚠️ Its API still has no authentication.
- **68-71** Database address and login, and Eureka's address.
- **72-73** LLM variables it never uses.
- **84-96** A gateway. No `ports`, so it is reachable only through Nginx. It gets the database login, your Groq key and the admin secret from `.env`; line 96 points at Ollama **on your laptop** (`host.docker.internal`).
- **97-107** Startup order for the gateway.
- **108-113** Healthcheck on port 9081, a separate management port that is never published.

`gateway-2` and `gateway-3` (lines 117-181) are identical copies.

**`docker-compose.yml`**
```yaml
183    nginx:
184      image: nginx:1.31.2
185      ports:
186        - "80:80"
187      volumes:
188        - ./nginx/nginx.conf:/etc/nginx/nginx.conf:ro
189      depends_on:
190        gateway-1:
191          condition: service_healthy
192        gateway-2:
193          condition: service_healthy
194        gateway-3:
195          condition: service_healthy
196      networks:
197        - gateway-net
198
199  networks:
200    gateway-net:
201      driver: bridge
202
203  volumes:
204    postgres-data:
```

- Nginx is the only public entrance (port 80). Its config file is mounted in.
- **189-195** It starts only once all three gateways are **healthy**, so early requests do not get a 502.
- **199-204** A private bridge network and the database volume.

### 2.2 Dockerfiles

**`gateway-service/Dockerfile`**
```dockerfile
  1  # Stage 1: compile the jar from source
  2  FROM maven:3.9-eclipse-temurin-21 AS build
  3  WORKDIR /build
  4  # Dependencies get their own layer, so they are only downloaded again when pom.xml changes
  5  COPY pom.xml .
  6  RUN mvn -B dependency:go-offline
  7  COPY src ./src
  8  RUN mvn -B package -DskipTests
  9
 10  # Stage 2: run it on a small JRE-only image
 11  FROM eclipse-temurin:21-jre-alpine
 12  WORKDIR /app
 13  COPY --from=build /build/target/gateway-service-0.0.1-SNAPSHOT.jar app.jar
 14  EXPOSE 8081
 15  ENTRYPOINT ["java", "-jar", "app.jar"]
```

This is a **multi-stage build**: Docker compiles the code itself, so an image can never contain an old jar.

- **2-3** Stage 1 has Maven and a JDK.
- **5-6** Copy only `pom.xml` and download dependencies. Docker caches this layer until `pom.xml` changes.
- **7-8** Copy the source and build. Tests are skipped here because they need Docker themselves.
- **11-13** Stage 2 starts from a small Java 21 runtime and takes only the jar from stage 1.
- **14** Documents the port (does not publish it).
- **15** The command the container runs, which leads to `main`.

The other services are the same. Config Server's also copies `config-repo` into the image.

### 2.3 Eureka server: the phone book

**`eureka-server/src/main/java/com/ai/eureka_server/EurekaServerApplication.java`**
```java
  7  @SpringBootApplication
  8  @EnableEurekaServer
  9  public class EurekaServerApplication {
 10
 11  	public static void main(String[] args) {
 12  		SpringApplication.run(EurekaServerApplication.class, args);
 13  	}
 14
 15  }
```

- `@SpringBootApplication` combines three things: this is a configuration class, auto-configure from what is on the classpath, and scan this package for components.
- `@EnableEurekaServer` turns the app into a service registry.
- `SpringApplication.run` creates the Spring container and starts the embedded web server.

**`eureka-server/src/main/resources/application.yaml`**
```yaml
  1  server:
  2    port: 8761
  3
  4  spring:
  5    application:
  6      name: eureka-server
  7
  8  eureka:
  9    client:
 10      register-with-eureka: false
 11      fetch-registry: false
 12    server:
 13      enable-self-preservation: false
```

- Port 8761. `register-with-eureka` and `fetch-registry` are off because it **is** the registry.
- `enable-self-preservation: false`: remove dead instances instead of keeping them when heartbeats drop. Handy in development, risky in production.

### 2.4 Config server: settings in one place

**`config-server/src/main/java/com/ai/config_server/ConfigServerApplication.java`**
```java
  7  @SpringBootApplication
  8  @EnableConfigServer
  9  public class ConfigServerApplication {
 10
 11  	public static void main(String[] args) {
 12  		SpringApplication.run(ConfigServerApplication.class, args);
 13  	}
 14
 15  }
```

**`config-server/src/main/resources/application.yaml`**
```yaml
  1  server:
  2    port: 8888
  3
  4  spring:
  5    application:
  6      name: config-server
  7    cloud:
  8      config:
  9        server:
 10          native:
 11            search-locations: file:///Users/kanav/Documents/WorkSpace/Projects/distributed-ai-gateway/config-repo
 12    profiles:
 13      active: native
 14
 15  eureka:
 16    client:
 17      service-url:
 18        defaultZone: http://localhost:8761/eureka
 19    instance:
 20      prefer-ip-address: true
```

- `@EnableConfigServer` exposes `GET /{application}/{profile}`, for example `/gateway-service/default`.
- `profiles.active: native` means "read files from disk" rather than from a git repository.
- `search-locations` is the folder to read (overridden in Docker).

### 2.5 The configuration the services receive

**`config-repo/gateway-service.yml`**
```yaml
  1  # config-repo/gateway-service.yml
  2  llm:
  3    provider:
  4      ollama:
  5        base-url: http://host.docker.internal:11434/v1/chat/completions
  6        model: llama3.2:1b
  7      groq:
  8        api-key: ${GROQ_API_KEY}
  9        base-url: https://api.groq.com/openai/v1/chat/completions
 10        model: llama-3.1-8b-instant
 11      primary: ollama
 12
 13  ratelimit:
 14    capacity: 5
 15    refill-rate-per-second: 0.0167
 16
 17  resilience4j:
 18    circuitbreaker:
 19      instances:
 20        ollama:
 21          sliding-window-size: 5
 22          failure-rate-threshold: 50
 23          wait-duration-in-open-state: 15s
 24          permitted-number-of-calls-in-half-open-state: 2
 25        groq:
 26          sliding-window-size: 5
 27          failure-rate-threshold: 50
 28          wait-duration-in-open-state: 15s
 29          permitted-number-of-calls-in-half-open-state: 2
 30
 31  spring:
 32    datasource:
 33      url: jdbc:postgresql://localhost:5432/cost_tracking
 34      username: postgres
 35      password: ${POSTGRES_PASSWORD}
 36    jpa:
 37      hibernate:
 38        ddl-auto: update
 39      show-sql: true
 40    data:
 41      redis:
 42        host: redis
 43        port: 6379
```

- **2-11** Two providers. `${GROQ_API_KEY}` is filled in from the gateway's environment. `primary: ollama` decides who is tried first.
- **13-15** Bucket size 5; refill 0.0167 tokens per second, about **1 per minute**.
- **17-29** One circuit breaker per provider (explained in 4.7).
- **31-39** Postgres connection. `ddl-auto: update` lets Hibernate create or alter tables. `show-sql` prints SQL.
- **40-43** Redis host.

**`config-repo/cost-tracking-service.yml`**
```yaml
  1  spring:
  2    datasource:
  3      url: jdbc:postgresql://localhost:5432/cost_tracking
  4      username: postgres
  5      password: ${POSTGRES_PASSWORD}
  6    jpa:
  7      hibernate:
  8        ddl-auto: update
  9      show-sql: true
```

The password is a placeholder, so nothing secret is committed. In Docker, `SPRING_DATASOURCE_PASSWORD` overrides it anyway. (An old password is still in the git history, so it must never be reused.)

**Precedence:** environment variable → Config Server → the service's own `application.yaml`. So `localhost:5432` above is replaced by `SPRING_DATASOURCE_URL` in Docker.

### 2.6 Gateway startup

**`gateway-service/src/main/resources/application.yaml`**
```yaml
  1  server:
  2    port: 8081
  3
  4  spring:
  5    application:
  6      name: gateway-service
  7    config:
  8      import: "configserver:http://config-server:8888"
  9    cloud:
 10      config:
 11        retry:
 12          max-attempts: 10
 13          initial-interval: 3000
 14          max-interval: 10000
 15          multiplier: 1.5
 16        fail-fast: true
 17    datasource:
 18      hikari:
 19        # milliseconds; the default of 30s keeps clients waiting when Postgres is down
 20        connection-timeout: 5000
 21    data:
 22      redis:
 23        host: localhost
 24        port: 6379
 25        connect-timeout: 2s
 26        timeout: 2s
 27
 28  eureka:
 29    client:
 30      service-url:
 31        defaultZone: http://localhost:8761/eureka
 32    instance:
 33      prefer-ip-address: true
 34
 35  # Required to call /admin endpoints (X-Admin-Secret header). If empty, they are all rejected.
 36  admin:
 37    secret: ${ADMIN_SECRET:}
 38
 39  # Timeouts for outgoing calls. A request can try both providers, so keep proxy_read_timeout in
 40  # nginx/nginx.conf above twice the llm.http sum. Usage logging runs in the background.
 41  llm:
 42    http:
 43      connect-timeout: 2s
 44      read-timeout: 25s
 45  internal:
 46    http:
 47      connect-timeout: 2s
 48      read-timeout: 3s
 49
 50  # Window sizes and thresholds live in the config server; this says which errors do not count
 51  resilience4j:
 52    circuitbreaker:
 53      instances:
 54        ollama:
 55          ignore-exception-predicate: com.ai.gateway_service.config.RejectedRequestPredicate
 56        groq:
 57          ignore-exception-predicate: com.ai.gateway_service.config.RejectedRequestPredicate
 58
 59  # Health endpoint for the container healthcheck, on a port that stays inside the Docker network
 60  management:
 61    server:
 62      port: 9081
 63    endpoints:
 64      web:
 65        exposure:
 66          include: health
```

- **1-2** Port 8081.
- **4-6** The name is used to ask for config and to register in Eureka.
- **7-8** "Before creating beans, fetch my config from this server."
- **9-16** Retry settings; `fail-fast: true` means stop if config cannot be fetched (Docker then restarts it).
- **17-20** Wait at most 5 s for a database connection (the default is 30 s).
- **21-26** Redis defaults, overridden to `redis`, with 2 s timeouts.
- **28-33** Eureka address; register by IP rather than hostname.
- **35-37** The admin secret. The `:` gives an empty default, and empty means every admin request is refused.
- **41-48** Timeouts for providers (long, because LLMs are slow) and for our own services (short).
- **51-57** Which errors the breakers ignore (4.7).
- **60-66** Only the `health` endpoint is exposed, on port 9081.

**`gateway-service/src/main/java/com/ai/gateway_service/GatewayServiceApplication.java`**
```java
  7  @SpringBootApplication
  8  @EnableAsync
  9  public class GatewayServiceApplication {
 10
 11  	public static void main(String[] args) {
 12  		SpringApplication.run(GatewayServiceApplication.class, args);
 13  	}
 14
 15  }
```

`@EnableAsync` lets `@Async` methods run on another thread (see 4.8).

Then Spring, in this order:
1. Loads configuration (local file, then Config Server, then environment).
2. Scans `com.ai.gateway_service` for `@Component`, `@Service`, `@Repository`, `@RestController`, `@Configuration`, `@RestControllerAdvice`.
3. Creates beans, each after the ones its constructor needs.
4. Hibernate creates or updates the `api_keys` table.
5. Starts Tomcat on 8081 and registers with Eureka.

### 2.7 Beans you declare yourself

**`G/config/RedisConfig.java`**
```java
 11  @Configuration
 12  public class RedisConfig {
 13
 14      @Bean
 15      public RedisTemplate<String, String> redisTemplate(RedisConnectionFactory connectionFactory) {
 16          RedisTemplate<String, String> template = new RedisTemplate<>();
 17          template.setConnectionFactory(connectionFactory);
 18          template.setKeySerializer(new StringRedisSerializer());
 19          template.setValueSerializer(new StringRedisSerializer());
 20          return template;
 21      }
 22
 23      @Bean
 24      public DefaultRedisScript<Long> tokenBucketScript() {
 25          DefaultRedisScript<Long> script = new DefaultRedisScript<>();
 26          script.setLocation(new ClassPathResource("script/token_bucket.lua"));
 27          script.setResultType(Long.class);
 28          return script;
 29      }
 30  }
```

- `@Configuration` + `@Bean`: the returned object becomes a bean.
- `RedisTemplate<String, String>` is the Redis client. The `StringRedisSerializer`s store keys and values as readable text instead of Java binary.
- `DefaultRedisScript<Long>` loads the Lua file once and declares that it returns a number.

**`G/config/RestTemplateConfig.java`**
```java
 12  /**
 13   * Every outgoing HTTP call has a timeout. Without one, a hung server holds the request forever
 14   * and the failover to the next provider never starts.
 15   */
 16  @Configuration
 17  public class RestTemplateConfig {
 18
 19      /** Used to call the LLM providers. */
 20      @Bean
 21      public RestTemplate restTemplate(
 22              @Value("${llm.http.connect-timeout:2s}") Duration connectTimeout,
 23              @Value("${llm.http.read-timeout:25s}") Duration readTimeout) {
 24          return withTimeouts(connectTimeout, readTimeout);
 25      }
 26
 27      /** Used to call our own services through Eureka. Much shorter: they should answer quickly. */
 28      @Bean
 29      @LoadBalanced
 30      public RestTemplate loadBalancedRestTemplate(
 31              @Value("${internal.http.connect-timeout:2s}") Duration connectTimeout,
 32              @Value("${internal.http.read-timeout:3s}") Duration readTimeout) {
 33          return withTimeouts(connectTimeout, readTimeout);
 34      }
 35
 36      private static RestTemplate withTimeouts(Duration connectTimeout, Duration readTimeout) {
 37          SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
 38          factory.setConnectTimeout(connectTimeout);
 39          factory.setReadTimeout(readTimeout);
 40          return new RestTemplate(factory);
 41      }
 42  }
```

- `RestTemplate` makes outgoing HTTP calls. There are two:
  - the plain one, for Ollama and Groq (real URLs);
  - the `@LoadBalanced` one, where the host in a URL is a **service name** looked up in Eureka.
- With two beans of one type, Spring chooses by constructor parameter name (`restTemplate`) or by `@Qualifier`.
- **36-41** Both get a *connect* timeout (how long to reach the server) and a *read* timeout (how long to wait for data). `RestTemplate` has none by default, so a hung provider would block forever and failover would never start.

### 2.8 Security setup

There are two main filter chains: one for `/admin/**`, one for everything else. The first whose matcher fits a request handles it.

**`G/security/SecurityConfig.java`**
```java
 23  @Configuration
 24  @EnableWebSecurity
 25  public class SecurityConfig {
 26
 27      // Admin endpoints need the admin secret. A client API key does not work here.
 28      // securityMatcher matches the decoded path, the same way the controllers are matched,
 29      // so an encoded URL such as /%61dmin/keys cannot slip past it.
 30      @Bean
 31      @Order(1)
 32      public SecurityFilterChain adminFilterChain(HttpSecurity http,
 33                                                  @Value("${admin.secret:}") String adminSecret) throws Exception {
 34          http
 35                  .securityMatcher("/admin/**")
 36                  .cors(cors -> cors.configurationSource(corsConfigurationSource()))
 37                  .csrf(csrf -> csrf.disable())
 38                  .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
 39                  .authorizeHttpRequests(auth -> auth.anyRequest().hasRole("ADMIN"))
 40                  .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, ex) -> {
 41                      response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
 42                      response.setContentType("application/json");
 43                      response.getWriter().write("{\"error\":\"invalid_admin_secret\",\"message\":\"A valid "
 44                              + AdminSecretFilter.HEADER + " header is required\"}");
 45                  }))
 46                  .addFilterBefore(new AdminSecretFilter(adminSecret), UsernamePasswordAuthenticationFilter.class);
 47          return http.build();
 48      }
```

- **23-24** A configuration class that switches on Spring Security.
- **31** Lower `@Order` is checked first.
- **35** This chain only handles `/admin/**`. Matching the *decoded* path matters: `/%61dmin/keys` is also `/admin/keys`.
- **36** Apply the CORS rules below.
- **37** CSRF off. CSRF attacks rely on browsers sending cookies automatically; this API uses a header the caller must add.
- **38** `STATELESS`: no server session, so any gateway can serve any request.
- **39** Only callers with the `ADMIN` role get through.
- **40-45** Everyone else gets a 401 in the same JSON shape as other errors.
- **46** The filter that grants the role.

**`G/security/AdminSecretFilter.java`**
```java
 24  public class AdminSecretFilter extends OncePerRequestFilter {
 25
 26      public static final String HEADER = "X-Admin-Secret";
 27
 28      private static final Logger log = LoggerFactory.getLogger(AdminSecretFilter.class);
 29
 30      private final byte[] adminSecret;
 31
 32      public AdminSecretFilter(String adminSecret) {
 33          if (adminSecret == null || adminSecret.isBlank()) {
 34              log.warn("ADMIN_SECRET is not set: every /admin request will be rejected");
 35              this.adminSecret = null;
 36          } else {
 37              this.adminSecret = adminSecret.getBytes(StandardCharsets.UTF_8);
 38          }
 39      }
 40
 41      @Override
 42      protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
 43              throws ServletException, IOException {
 44          String supplied = request.getHeader(HEADER);
 45          // MessageDigest.isEqual does not stop at the first wrong byte, so timing does not reveal the secret
 46          if (adminSecret != null && supplied != null
 47                  && MessageDigest.isEqual(adminSecret, supplied.getBytes(StandardCharsets.UTF_8))) {
 48              SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
 49                      "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
 50          }
 51          filterChain.doFilter(request, response);
 52      }
 53  }
```

- **32-39** With no secret configured, nobody is an admin. It **fails closed**.
- **44-50** If the `X-Admin-Secret` header matches, mark the request as `ROLE_ADMIN`. It never rejects; the chain above does that.
- **45-47** `MessageDigest.isEqual` takes the same time wherever the first wrong byte is, so an attacker cannot guess the secret byte by byte from response times.

**`G/security/SecurityConfig.java`**
```java
 50      // Everything else: client API keys, checked by ApiKeyAuthFilter
 51      @Bean
 52      @Order(2)
 53      public SecurityFilterChain filterChain(HttpSecurity http,
 54                                             ApiKeyRepository apiKeyRepository,
 55                                             ApiKeyHasher apiKeyHasher,
 56                                             @Qualifier("handlerExceptionResolver")
 57                                             HandlerExceptionResolver exceptionResolver) throws Exception {
 58          http
 59                  .cors(cors -> cors.configurationSource(corsConfigurationSource()))
 60                  .csrf(csrf -> csrf.disable())
 61                  .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
 62                  .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
 63                  .addFilterBefore(new ApiKeyAuthFilter(apiKeyRepository, apiKeyHasher, exceptionResolver),
 64                          UsernamePasswordAuthenticationFilter.class);
 65          return http.build();
 66      }
```

- **52** Checked second, with no matcher, so it takes everything else.
- **56-57** Lets the filter turn exceptions into proper responses (4.2).
- **62** `permitAll()`: Spring Security itself blocks nothing here. **Your filter does all the authentication.**
- **63-64** The filter is created here and is not a bean, because Spring Boot would also apply a filter bean to every path, including `/admin`.

A third small chain, `G/config/ManagementSecurityConfig.java`, lets the container healthcheck read `/actuator/health` without a key.

**`G/security/SecurityConfig.java`**
```java
 68      @Bean
 69      public CorsConfigurationSource corsConfigurationSource() {
 70          CorsConfiguration configuration = new CorsConfiguration();
 71          configuration.setAllowedOrigins(List.of(
 72                  "http://localhost:5500",
 73                  "http://127.0.0.1:5500"
 74          ));
 75          configuration.setAllowedMethods(List.of(
 76                  "GET",
 77                  "POST",
 78                  "PUT",
 79                  "DELETE",
 80                  "OPTIONS"
 81          ));
 82          configuration.setAllowedHeaders(List.of(
 83                  "Authorization",
 84                  "Content-Type"
 85          ));
 86          configuration.setAllowCredentials(false);
 87          UrlBasedCorsConfigurationSource source =
 88                  new UrlBasedCorsConfigurationSource();
 89          source.registerCorsConfiguration("/**", configuration);
 90          return source;
 91      }
 92  }
```

CORS controls which **browser** pages may call the API: here only a page on port 5500, with the listed methods and headers, no cookies, on every path. It does not stop `curl` or other servers.

---

## 3. Request 1: creating an API key

```
curl -X POST http://localhost/admin/keys -H "X-Admin-Secret: <your-admin-secret>" -H "Content-Type: application/json" -d '{"clientName":"demo","rateLimitCapacity":5}'
```

Path: Nginx → admin filter chain → `AdminController` → Postgres.

### 3.1 Nginx

**`nginx/nginx.conf`**
```nginx
  1  # nginx/nginx.conf
  2  events {}
  3  http {
  4      upstream gateway_cluster {
  5          server gateway-1:8081;
  6          server gateway-2:8081;
  7          server gateway-3:8081;
  8      }
  9      server {
 10          listen 80;
 11          location / {
 12              proxy_pass http://gateway_cluster;
 13              proxy_connect_timeout 3s;
 14              # Above the gateway's worst case: two provider timeouts (about 54s),
 15              # so a slow request gets the gateway's own answer and not an Nginx 504
 16              proxy_read_timeout 70s;
 17              proxy_set_header Host $host;
 18              proxy_set_header X-Real-IP $remote_addr;
 19          }
 20      }
 21  }
```

- **2** Required block; defaults are fine.
- **4-8** The group of three gateways. With nothing else specified, Nginx uses **round robin**.
- **9-11** Listen on 80 and match every path.
- **12** Forward to the group.
- **13-16** Timeouts. The read timeout is longer than the gateway's worst case (two providers at 27 s each), so the client gets the gateway's own error, not Nginx's 504.
- **17-18** Pass along the original host and client IP.
- Note: this list is static. Nginx does not ask Eureka.

### 3.2 The admin check

The `/admin/**` chain (2.8) needs the right `X-Admin-Secret` header. Otherwise the answer is 401 `invalid_admin_secret` and the controller never runs. A client API key does not work here.

### 3.3 The request body

**`G/payloads/GenerateKeyRequestDTO.java`**
```java
  7  public class GenerateKeyRequestDTO {
  8      @NotBlank
  9      @Size(max = 100)
 10      private String clientName;
 11
 12      // Optional. Below 1 the bucket could never hold a whole token.
 13      @DecimalMin("1")
 14      private Double rateLimitCapacity;
 15
 16      public String getClientName() { return clientName; }
 17      public void setClientName(String clientName) { this.clientName = clientName; }
 18      public Double getRateLimitCapacity() { return rateLimitCapacity; }
 19      public void setRateLimitCapacity(Double rateLimitCapacity) { this.rateLimitCapacity = rateLimitCapacity; }
 20  }
```

A DTO is a plain class for data crossing the API. Jackson (the JSON library) creates it and calls the setters.

- **8-9** The name must be present, not blank, and at most 100 characters.
- **13** If a capacity is given, it must be at least 1.

### 3.4 The controller

**`G/controller/AdminController.java`**
```java
 21  @RestController
 22  @RequestMapping("/admin")
 23  public class AdminController {
 24      private final ApiKeyRepository apiKeyRepository;
 25      private final ApiKeyHasher apiKeyHasher;
 26
 27      @Value("${ratelimit.capacity}")
 28      private double defaultCapacity;
 29
 30      public AdminController(ApiKeyRepository apiKeyRepository, ApiKeyHasher apiKeyHasher) {
 31          this.apiKeyRepository = apiKeyRepository;
 32          this.apiKeyHasher = apiKeyHasher;
 33      }
 34
 35      @PostMapping("/keys")
 36      public ResponseEntity<Map<String, String>> generateKey(@Valid @RequestBody GenerateKeyRequestDTO request) {
 37          // The client name keys the rate limit and usage history, so two keys must not share it
 38          if (apiKeyRepository.existsByClientName(request.getClientName())) {
 39              throw new ClientAlreadyExistsException(request.getClientName());
 40          }
 41
 42          SecureRandom random = new SecureRandom();
 43          byte[] randomBytes = new byte[32];
 44          random.nextBytes(randomBytes);
 45          String rawKey = "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
 46
 47          String hashed = apiKeyHasher.hash(rawKey);
 48
 49          ApiKey apiKey = new ApiKey(
 50                  request.getClientName(),
 51                  hashed,
 52                  request.getRateLimitCapacity() != null ? request.getRateLimitCapacity() : defaultCapacity
 53          );
 54          try {
 55              apiKeyRepository.save(apiKey);
 56          } catch (DataIntegrityViolationException e) {
 57              // Another request created the same client after the check above
 58              if (apiKeyRepository.existsByClientName(request.getClientName())) {
 59                  throw new ClientAlreadyExistsException(request.getClientName());
 60              }
 61              throw e;
 62          }
 63
 64          // Raw key is returned ONLY here once, it's never retrievable again
 65          return ResponseEntity.ok(Map.of("apiKey", rawKey, "clientName", request.getClientName()));
 66      }
 67  }
```

- **21-22** `@RestController`: return values are written as JSON. All paths start with `/admin`.
- **24-33** The repository and hasher are injected; the default capacity comes from config.
- **35-36** Handles `POST /admin/keys`; `@RequestBody` converts the JSON into the DTO and `@Valid` applies its rules. A broken rule gives a 400.
- **37-40** The name must be unused, because it identifies the client's rate limit and usage history. A repeat gives a 409.
- **42-44** 32 random bytes from `SecureRandom`, which is unpredictable, unlike `Random`.
- **45** Encode as URL-safe text and prefix `sk-`.
- **47** Hash it.
- **49-53** Build the entity.
- **54-62** Insert the row. Two requests could both pass the check on line 38, so the **database constraint** is the real guard; this turns its error into the same 409.
- **65** Return the raw key. It is never stored, so this is the only time you can see it.

### 3.5 Hashing

**`G/util/ApiKeyHasher.java`**
```java
  9  @Component
 10  public class ApiKeyHasher {
 11      public String hash(String rawKey) {
 12          try {
 13              MessageDigest digest = MessageDigest.getInstance("SHA-256");
 14              byte[] hashBytes = digest.digest(rawKey.getBytes());
 15              return Base64.getEncoder().encodeToString(hashBytes);
 16          } catch (NoSuchAlgorithmException e) {
 17              throw new RuntimeException("SHA-256 not available", e);
 18          }
 19      }
 20  }
```

- `@Component` makes it a bean.
- SHA-256 turns the key into 32 bytes, stored as Base64 text. It cannot be reversed.
- `NoSuchAlgorithmException` is a checked exception that will not happen on a normal JVM, so it is wrapped.
- **Why not bcrypt?** bcrypt protects weak human passwords by being slow and salted. These keys have 256 random bits, and you must look a key up by its hash, which a random salt would prevent.

### 3.6 The entity and repository

**`G/model/ApiKey.java`**
```java
  8  @Entity
  9  // Declared on the table, not on the column, so that ddl-auto=update also adds it to an existing table
 10  @Table(name = "api_keys",
 11          uniqueConstraints = @UniqueConstraint(name = "uk_api_keys_client_name", columnNames = "client_name"))
 12  public class ApiKey {
 13      @Id
 14      @GeneratedValue(strategy = GenerationType.UUID)
 15      private UUID id;
 16
 17      @Column(name = "client_name", nullable = false)
 18      private String clientName;
 19
 20      @Column(name = "hashed_key", nullable = false, unique = true)
 21      private String hashedKey;
 22
 23      @Column(name = "rate_limit_capacity", nullable = false)
 24      private Double rateLimitCapacity = 5.0;
 25
 26      @Column(nullable = false)
 27      private boolean active = true;
 28
 29      @Column(name = "created_at", nullable = false)
 30      private LocalDateTime createdAt = LocalDateTime.now();
 31
 32      public ApiKey() {}
 33
 34      public ApiKey(String clientName, String hashedKey, Double rateLimitCapacity) {
 35          this.clientName = clientName;
 36          this.hashedKey = hashedKey;
 37          this.rateLimitCapacity = rateLimitCapacity;
 38      }
```

- **8-11** `@Entity`: this class maps to the table `api_keys`. The unique constraint on `client_name` is declared on the table so that Hibernate also adds it to an existing database.
- **13-15** Primary key, a generated UUID.
- **17-30** Columns. `hashed_key` is unique, which also gives it an index. `active` allows disabling a key.
- **32** JPA requires a no-argument constructor.
- **34-38** The constructor the controller uses.
- The rest of the file is getters and setters.

**`G/repository/ApiKeyRepository.java`**
```java
  9  public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {
 10      Optional<ApiKey> findByHashedKeyAndActiveTrue(String hashedKey);
 11
 12      boolean existsByClientName(String clientName);
 13  }
```

You write only an interface. Spring Data generates the implementation: `JpaRepository` gives `save`, `findById` and so on, and the method **name** `findByHashedKeyAndActiveTrue` becomes a query. `existsByClientName` works the same way.

Roughly the SQL involved:
```sql
INSERT INTO api_keys (id, client_name, hashed_key, rate_limit_capacity, active, created_at) VALUES (?,?,?,?,?,?);
SELECT * FROM api_keys WHERE hashed_key = ? AND active = true;
```

---

## 4. Request 2: a chat message (the main flow)

```
curl -X POST http://localhost/v1/chat -H "Authorization: Bearer sk-..." -H "Content-Type: application/json" -d '{"prompt":"hi"}'
```

```
Nginx → ApiKeyAuthFilter → ChatController → RateLimiter (Redis)
      → ChatServiceImpl → Ollama, else Groq → log usage → response
```

### 4.1 Nginx picks a gateway
As in 3.1.

### 4.2 Authentication

**`G/security/ApiKeyAuthFilter.java`**
```java
 21  // Deliberately not a @Component: Spring Boot would also register it as a servlet filter
 22  // for every path, including /admin. SecurityConfig creates it instead.
 23  public class ApiKeyAuthFilter extends OncePerRequestFilter {
 24
 25      private final ApiKeyRepository apiKeyRepository;
 26      private final ApiKeyHasher apiKeyHasher;
 27      private final HandlerExceptionResolver exceptionResolver;
 28
 29      public ApiKeyAuthFilter(ApiKeyRepository apiKeyRepository, ApiKeyHasher apiKeyHasher,
 30                              HandlerExceptionResolver exceptionResolver) {
 31          this.apiKeyRepository = apiKeyRepository;
 32          this.apiKeyHasher = apiKeyHasher;
 33          this.exceptionResolver = exceptionResolver;
 34      }
 35
 36      @Override
 37      protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
 38          if (request.getMethod().equalsIgnoreCase("OPTIONS")) {
 39              filterChain.doFilter(request, response);
 40              return;
 41          }
 42
 43          String authHeader = request.getHeader("Authorization");
 44          if(authHeader == null || !authHeader.startsWith("Bearer ")) {
 45              response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
 46              response.setContentType("application/json");
 47              response.getWriter().write("{\"error\":\"missing_api_key\",\"message\":\"Authorization: Bearer <key> header required\"}");
 48              return;
 49          }
```

- **23** Extends `OncePerRequestFilter`, so it runs once per request.
- **25-34** Needs the repository, the hasher and the exception resolver.
- **36-37** Called for each request. `filterChain.doFilter` means "continue"; returning without it stops the request.
- **38-41** `OPTIONS` is the browser's CORS preflight, which carries no key.
- **43-49** No header, or not starting with `Bearer `: write 401 JSON and stop.

**`G/security/ApiKeyAuthFilter.java`**
```java
 51          String rawKey = authHeader.substring(7);
 52          String hashedKey = apiKeyHasher.hash(rawKey);
 53
 54          Optional<ApiKey> apiKeyOpt;
 55          try {
 56              apiKeyOpt = apiKeyRepository.findByHashedKeyAndActiveTrue(hashedKey);
 57          } catch (DataAccessException | TransactionException e) {
 58              // Exceptions in a filter do not reach GlobalExceptionHandler by themselves
 59              if (exceptionResolver.resolveException(request, response, null, e) == null) {
 60                  throw e;
 61              }
 62              return;
 63          }
 64
 65          if (apiKeyOpt.isEmpty()) {
 66              response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
 67              response.setContentType("application/json");
 68              response.getWriter().write("{\"error\":\"invalid_api_key\",\"message\":\"API key is invalid or inactive\"}");
 69              return;
 70          }
 71          ApiKey apiKey = apiKeyOpt.get();
```

- **51** Drop the first 7 characters (`"Bearer "`).
- **52-56** Hash what was sent and look for an active key with that hash. **A database query on every request.**
- **57-63** If Postgres is down, hand the error to `GlobalExceptionHandler` (4.10), which answers 503. Filters run before controllers, so this does not happen by itself.
- **65-70** Not found: 401.
- **71** Take the entity out of the `Optional` (a box that may be empty).

**`G/security/ApiKeyAuthFilter.java`**
```java
 73          // Attach the verified client identity to the request so downstream code (controller) can use it
 74          request.setAttribute("clientId", apiKey.getClientName());
 75          request.setAttribute("rateLimitCapacity", apiKey.getRateLimitCapacity());
 76
 77          UsernamePasswordAuthenticationToken authToken =
 78                  new UsernamePasswordAuthenticationToken(apiKey.getClientName(), null, List.of());
 79          SecurityContextHolder.getContext().setAuthentication(authToken);
 80
 81          filterChain.doFilter(request, response);
 82      }
 83  }
```

- **74-75** Attach the identity and this key's own limit to the request; the controller reads both.
- **77-79** Tell Spring Security who this is. The three-argument constructor marks the token as authenticated; `List.of()` means no roles.
- **81** Continue to the controller.

### 4.3 The controller

**`G/payloads/ChatRequestDTO.java`**
```java
  6  public class ChatRequestDTO {
  7      public static final int MAX_PROMPT_LENGTH = 10_000;
  8
  9      @NotBlank
 10      @Size(max = MAX_PROMPT_LENGTH)
 11      private String prompt;
 12
 13      public String getPrompt() { return prompt; }
 14      public void setPrompt(String prompt) { this.prompt = prompt; }
 15  }
```

The prompt must not be blank and may have at most 10,000 characters.

**`G/controller/ChatController.java`**
```java
 14  @RestController
 15  @RequestMapping("/v1")
 16  public class ChatController {
 17
 18      private final ChatService chatService;
 19      private final RateLimiterService rateLimiterService;
 20
 21      public ChatController(ChatService chatService, RateLimiterService rateLimiterService) {
 22          this.chatService = chatService;
 23          this.rateLimiterService = rateLimiterService;
 24      }
 25
 26      @PostMapping("/chat")
 27      public ResponseEntity<ChatResponseDTO> chat(
 28              @Valid @RequestBody ChatRequestDTO request,
 29              HttpServletRequest httpRequest) {
 30
 31          String clientId = (String) httpRequest.getAttribute("clientId");
 32
 33          // Rate limiting, with the capacity stored on this client's key
 34          Double capacity = (Double) httpRequest.getAttribute("rateLimitCapacity");
 35          if(!rateLimiterService.allowRequest(clientId, capacity)) {
 36              throw new RateLimitExceededException("Rate limit exceeded for client: " + clientId);
 37          }
 38          // handling request
 39          return ResponseEntity.ok(chatService.handleChat(request, clientId));
 40      }
 41  }
```

- **14-16** Handles paths under `/v1`.
- **18-24** Depends on two **interfaces**, so implementations can be swapped or mocked.
- **26-29** `POST /v1/chat`; `@Valid` rejects a bad body with a 400 before anything else runs, so it costs no token and never reaches a provider.
- **31** Read the identity the filter stored. It comes from the key, so the client cannot fake it.
- **34-37** Ask the limiter, with this key's capacity, **before** doing expensive work; throw if refused.
- **39** 200 with whatever the service returns.

### 4.4 Rate limiter: service layer

**`G/service/RateLimiterService.java`**
```java
  3  public interface RateLimiterService {
  4      public boolean allowRequest(String clientId, double capacity);
  5  }
```

**`G/service/impl/RateLimiterServiceImpl.java`**
```java
  8  @Service
  9  public class RateLimiterServiceImpl implements RateLimiterService {
 10
 11      private final RateLimiterRedisRepository rateLimiterRedisRepository;
 12
 13      public RateLimiterServiceImpl(RateLimiterRedisRepository rateLimiterRedisRepository) {
 14          this.rateLimiterRedisRepository = rateLimiterRedisRepository;
 15      }
 16
 17      @Override
 18      public boolean allowRequest(String clientId, double capacity) {
 19          return rateLimiterRedisRepository.tryConsume(clientId, capacity);
 20      }
```

A thin layer: it keeps the controller independent of Redis.

### 4.5 Rate limiter: Redis repository

**`G/repository/RateLimiterRedisRepository.java`**
```java
 10  @Repository
 11  public class RateLimiterRedisRepository {
 12      private final RedisTemplate<String, String> redisTemplate;
 13      private final DefaultRedisScript<Long> tokenBucketScript;
 14
 15      @Value("${ratelimit.refill-rate-per-second}")
 16      private double refillRatePerSecond;
 17
 18      public RateLimiterRedisRepository(RedisTemplate<String, String> redisTemplate,
 19                                        DefaultRedisScript<Long> tokenBucketScript) {
 20          this.redisTemplate = redisTemplate;
 21          this.tokenBucketScript = tokenBucketScript;
 22      }
 23
 24      public boolean tryConsume(String clientId, double capacity) {
 25          String tokensKey = "ratelimit:" + clientId + ":tokens";
 26          String lastRefillKey = "ratelimit:" + clientId + ":lastRefill";
 27
 28          Long result = redisTemplate.execute(
 29                  tokenBucketScript,
 30                  List.of(tokensKey, lastRefillKey),
 31                  String.valueOf(capacity),
 32                  String.valueOf(refillRatePerSecond),
 33                  String.valueOf(System.currentTimeMillis())
 34          );
 35
 36          return result != null && result == 1L; // if both true, return true;
 37      }
 38  }
```

- **10** `@Repository`: a data-access bean.
- **15-16** The refill rate is one setting for everybody; the **capacity** is passed in per client.
- **24-26** Two Redis keys per client.
- **28-34** Run the script. The list becomes `KEYS`, the remaining strings `ARGV`. Spring sends the script's SHA first (`EVALSHA`) and the full text only if Redis does not have it.
- **36** Allowed only if the script returned 1.

### 4.6 The Lua script

**Token bucket:** each client has a bucket of up to 5 tokens. A request costs 1. Tokens drip back over time.

**`gateway-service/src/main/resources/script/token_bucket.lua`**
```lua
  1  -- KEYS[1] = tokens key, KEYS[2] = last_refill key
  2  -- ARGV[1] = capacity, ARGV[2] = refill_rate_per_sec, ARGV[3] = now (ms)
  3
  4  local tokens_key = KEYS[1]
  5  local last_refill_key = KEYS[2]
  6
  7  local capacity = tonumber(ARGV[1])
  8  local refill_rate = tonumber(ARGV[2])
  9  local now = tonumber(ARGV[3])
 10
 11  local tokens = tonumber(redis.call('GET', tokens_key))
 12  local last_refill = tonumber(redis.call('GET', last_refill_key))
 13
 14  if tokens == nil then
 15      tokens = capacity
 16      last_refill = now
 17  end
 18
 19  local elapsed_seconds = (now - last_refill) / 1000.0
 20  local refill_amount = elapsed_seconds * refill_rate
 21  tokens = math.min(capacity, tokens + refill_amount)
 22
 23  local allowed = 0
 24  if tokens >= 1 then
 25      tokens = tokens - 1
 26      allowed = 1
 27  end
 28
 29  redis.call('SET', tokens_key, tostring(tokens))
 30  redis.call('SET', last_refill_key, tostring(now))
 31
 32  return allowed
```

- **4-9** Read the inputs; `tonumber` because arguments arrive as strings.
- **11-12** Load the saved state.
- **14-17** New client: start full.
- **19-21** Add tokens for the time passed, never above capacity. Nothing runs in the background; refill is calculated **when a request arrives**.
- **23-27** Spend one if there is at least one.
- **29-30** Save the new state.
- **32** (the last line) returns 1 or 0.

**Worked example** (capacity 5, 0.0167 per second):

| Time | Tokens before | Result | Tokens after |
|---|---|---|---|
| 0 s, 1st request | 5 | allowed | 4 |
| 0 s, requests 2 to 5 | 4 → 1 | allowed | 0 |
| 2 s, 6th | 0.03 | **429** | 0.03 |
| 62 s, 7th | 1.04 | allowed | 0.04 |

**Why Lua?** Without it, gateway 1 and gateway 2 could both read "1 token" and both spend it. Redis runs a whole script without interleaving other commands, so read-and-update is **atomic**.

Weak points to mention if pressed: the time comes from each gateway's clock (Redis `TIME` would be better), and the keys never expire.

### 4.7 The service: failover

**`G/service/ChatService.java`**
```java
  6  public interface ChatService {
  7      ChatResponseDTO handleChat(ChatRequestDTO request, String clientId);
  8
  9      ChatResponseDTO handleChat(ChatRequestDTO request);
 10  }
```

**`G/service/impl/ChatServiceImpl.java`**
```java
 16  @Service
 17  public class ChatServiceImpl implements ChatService {
 18      private final List<LlmProviderClient> providerClient;
 19      private final CostTrackingClient costTrackingClient;
 20
 21      @Value("${llm.provider.primary}")
 22      private String primaryProviderName;
 23
 24      public ChatServiceImpl(List<LlmProviderClient> providerClients, CostTrackingClient costTrackingClient) {
 25          this.providerClient = providerClients;
 26          this.costTrackingClient = costTrackingClient;
 27      }
 28
 29      @Override
 30      public ChatResponseDTO handleChat(ChatRequestDTO request) {
 31          return handleChat(request, "anonymous");
 32      }
```

- **18** Spring injects **every** `LlmProviderClient` bean into this list.
- **21-22** `primary` = `ollama`.
- **29-32** An overload for anonymous use. Nothing calls it.

**`G/service/impl/ChatServiceImpl.java`**
```java
 34      @Override
 35      public ChatResponseDTO handleChat(ChatRequestDTO request, String clientId) {
 36          // Order providers so the configured primary is tried first
 37          List<LlmProviderClient> orderedClients = providerClient.stream()
 38                  .sorted(Comparator.comparing(c -> !c.getProviderName().equals(primaryProviderName))).toList();
 39
 40          RuntimeException lastFailure = null;
 41
 42          for (LlmProviderClient client : orderedClients) {
 43              try {
 44                  LlmResponse result = client.sendPrompt(request.getPrompt());
 45                  costTrackingClient.logUsage(clientId, client.getProviderName(), result.totalTokens(), "success");
 46                  return new ChatResponseDTO(result.content(), client.getProviderName());
 47              } catch (Exception e) {
 48                  System.err.println("Provider [" + client.getProviderName() + "] failed: " + e.getMessage());
 49                  lastFailure = new RuntimeException(e);
 50              }
 51          }
 52          costTrackingClient.logUsage(clientId, "none", null, "failed");
 53          throw new AllProvidersFailedException("All providers failed", lastFailure);
 54      }
 55  }
```

- **37-38** Sort by "is this **not** the primary?". `false` sorts before `true`, so the primary comes first.
- **40** Remember the last error.
- **42** Try each provider in turn.
- **44** Send the prompt.
- **45-46** Success: log usage in the background and return the answer with the provider's name.
- **47-50** Any failure, including a timeout: print it and move on. **This loop is the failover.**
- **52-53** All failed: log it and throw. The client gets a 503.

**The provider interface** (the Strategy pattern: same operation, interchangeable implementations):

**`G/client/LlmProviderClient.java`**
```java
  3  public interface LlmProviderClient {
  4
  5      LlmResponse sendPrompt(String prompt);
  6
  7      String getProviderName();
  8  }
```

**`G/client/LlmResponse.java`**
```java
  3  /** totalTokens is null when the provider did not report usage. */
  4  public record LlmResponse(String content, Integer totalTokens) {
  5  }
```

A `record` is a short way to write an immutable data class. It carries the answer and the token count together.

**`G/client/impl/OllamaProviderClient.java`**
```java
 18  @Component
 19  public class OllamaProviderClient implements LlmProviderClient {
 20      private final RestTemplate restTemplate;
 21
 22      @Value("${llm.provider.ollama.base-url}")
 23      private String baseUrl;
 24
 25      @Value("${llm.provider.ollama.model}")
 26      private String model;
 27
 28      public OllamaProviderClient(RestTemplate restTemplate) {
 29          this.restTemplate = restTemplate;
 30      }
 31
 32      @Override
 33      @CircuitBreaker(name = "ollama")
 34      public LlmResponse sendPrompt(String prompt) {
 35          HttpHeaders headers = new HttpHeaders();
 36          headers.setContentType(MediaType.APPLICATION_JSON);
 37
 38          // Building the json to send to ollama
 39          Map<String, Object> body = Map.of(
 40                  "model", model,
 41                  "messages", List.of(Map.of("role", "user", "content", prompt))
 42          );
 43
 44          // bundles the body and header
 45          HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
 46
 47          ResponseEntity<OllamaChatResponse> response =
 48                  restTemplate.postForEntity(baseUrl, entity, OllamaChatResponse.class);
 49
 50          OllamaChatResponse completion = response.getBody();
 51          String content = completion.getChoices()
 52                  .get(0)
 53                  .getMessage()
 54                  .getContent();
 55          return new LlmResponse(content, completion.getTotalTokens());
 56
 57      }
 58
 59      @Override
 60      public String getProviderName() {
 61          return "ollama";
 62      }
 63
 64  }
```

- **20-30** The shared `RestTemplate`, plus URL and model from config.
- **33** `@CircuitBreaker(name = "ollama")` wraps the method using the settings with that name.
- **35-36** JSON request headers.
- **39-42** Body in the OpenAI chat format.
- **45** Body plus headers.
- **47-48** POST, and convert the JSON reply into `OllamaChatResponse`. A 4xx or 5xx status throws, and so does a timeout.
- **50-55** Return `choices[0].message.content` and the token count.
- **59-62** The name used for sorting and in the response.

**`G/payloads/OllamaChatResponse.java`**
```java
  7  public class OllamaChatResponse {
  8      private List<Choice> choices;
  9      private Usage usage;
 10
 11      public static class Usage {
 12          @JsonProperty("total_tokens")
 13          private Integer totalTokens;
 14          public Integer getTotalTokens() { return totalTokens; }
 15          public void setTotalTokens(Integer totalTokens) { this.totalTokens = totalTokens; }
 16      }
 17
 18      public static class Choice {
 19          private Message message;
 20          public Message getMessage() { return message; }
 21          public void setMessage(Message message) { this.message = message; }
 22      }
 23
 24      public static class Message {
 25          private String content;
 26          public String getContent() { return content; }
 27          public void setContent(String content) { this.content = content; }
 28      }
 29
 30      public List<Choice> getChoices() { return choices; }
 31      public void setChoices(List<Choice> choices) { this.choices = choices; }
 32      public Usage getUsage() { return usage; }
 33      public void setUsage(Usage usage) { this.usage = usage; }
 34
 35      public Integer getTotalTokens() { return usage != null ? usage.getTotalTokens() : null; }
 36  }
```

It mirrors only the parts of the reply that are needed; other fields are ignored. `@JsonProperty` maps the JSON name `total_tokens`. If a provider sends no `usage`, the count is `null`, meaning unknown, rather than a false 0.

**`G/client/impl/GroqProviderClient.java`**
```java
 18  @Component
 19  public class GroqProviderClient implements LlmProviderClient {
 20      private final RestTemplate restTemplate;
 21
 22      @Value("${llm.provider.groq.api-key}")
 23      private String apiKey;
 24
 25      @Value("${llm.provider.groq.base-url}")
 26      private String baseUrl;
 27
 28      @Value("${llm.provider.groq.model}")
 29      private String model;
 30
 31      public GroqProviderClient(RestTemplate restTemplate) {
 32          this.restTemplate = restTemplate;
 33      }
 34
 35      @Override
 36      @CircuitBreaker(name = "groq")
 37      public LlmResponse sendPrompt(String prompt) {
 38          HttpHeaders headers = new HttpHeaders();
 39          headers.setContentType(MediaType.APPLICATION_JSON);
 40          headers.setBearerAuth(apiKey);
 41
 42          Map<String, Object> body = Map.of(
 43                  "model", model,
 44                  "messages", List.of(Map.of("role", "user", "content", prompt))
 45          );
 46
 47          HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
 48
 49          ResponseEntity<OllamaChatResponse> response =
 50                  restTemplate.postForEntity(baseUrl, entity, OllamaChatResponse.class);
 51
 52          OllamaChatResponse completion = response.getBody();
 53          String content = completion.getChoices()
 54                  .get(0)
 55                  .getMessage()
 56                  .getContent();
 57          return new LlmResponse(content, completion.getTotalTokens());
 58      }
 59
 60      @Override
 61      public String getProviderName() {
 62          return "groq";
 63      }
 64  }
```

Same shape with three differences: an API key (**22-23**), sent as `Authorization: Bearer` (**40**), and its own breaker (**36**). Groq uses the same format, so the response class is reused.

**Circuit breaker states** (window 5, threshold 50%, wait 15 s, 2 trial calls):

```
CLOSED --(at least 3 of the last 5 calls failed)--> OPEN
OPEN --(15 s pass, next call arrives)--> HALF_OPEN
HALF_OPEN --(trial calls succeed)--> CLOSED
HALF_OPEN --(50% or more fail)--> OPEN
```

While open, the method is not run: `CallNotPermittedException` is thrown at once, the loop catches it and goes to Groq. The point is to **stop waiting on something known to be broken**. Each gateway has its own breaker state.

Not every error should count:

**`G/config/RejectedRequestPredicate.java`**
```java
 13  public class RejectedRequestPredicate implements Predicate<Throwable> {
 14
 15      // bad request, content too large, unprocessable content
 16      private static final Set<Integer> REJECTED_STATUSES = Set.of(400, 413, 422);
 17
 18      @Override
 19      public boolean test(Throwable failure) {
 20          return failure instanceof HttpClientErrorException error
 21                  && REJECTED_STATUSES.contains(error.getStatusCode().value());
 22      }
 23  }
```

A 400, 413 or 422 means the provider is healthy and refused **this request**. If those counted, one client's bad input could open the breaker for everyone. Timeouts, 5xx, 429, 401 and 404 still count.

### 4.8 Logging usage

`costTrackingClient.logUsage(...)` (lines 45 and 52 above) returns at once; the HTTP call runs on another thread. The code is in 5.1.

**Why it is in another bean.** Spring implements `@Async` with a **proxy**, a wrapper around the bean. An earlier version had an `@Async` method inside `ChatServiceImpl` and called it as `this.logUsageAsync(...)`. That call never passed through the wrapper, so it ran on the request thread and the user waited. Moving `@Async` to `CostTrackingClientImpl`, which is reached through its proxy, fixed it. `AsyncUsageLoggingTest` proves it.

⚠️ If the cost service is down, the record is lost. There is no retry or queue.

### 4.9 The response

**`G/payloads/ChatResponseDTO.java`**
```java
  3  public class ChatResponseDTO {
  4      private String response;
  5      private String providerUsed;
  6
  7      public ChatResponseDTO(String response, String providerUsed) {
  8          this.response = response;
  9          this.providerUsed = providerUsed;
 10      }
 11
 12      public String getResponse() { return response; }
 13      public String getProviderUsed() { return providerUsed; }
 14  }
```

Jackson calls the getters and produces:
```json
{"response": "Hello there!", "providerUsed": "ollama"}
```

### 4.10 Errors

**`G/exception/RateLimitExceededException.java`**
```java
  3  public class RateLimitExceededException extends RuntimeException {
  4      public RateLimitExceededException(String message) {
  5          super(message);
  6      }
  7  }
```

**`G/exception/GlobalExceptionHandler.java`**
```java
 16  @RestControllerAdvice
 17  public class GlobalExceptionHandler {
 18      @ExceptionHandler(RateLimitExceededException.class)
 19      public ResponseEntity<Map<String, String>> handleRateLimit(RateLimitExceededException ex) {
 20          return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
 21                  .body(Map.of("error", "rate_limit_exceeded", "message", ex.getMessage()));
 22      }
 23
 24      @ExceptionHandler(AllProvidersFailedException.class)
 25      public ResponseEntity<Map<String, String>> handleAllProvidersFailed(AllProvidersFailedException ex) {
 26          // the cause stays in the logs: it can hold provider URLs and error bodies
 27          return unavailable("providers_unavailable", "No LLM provider could answer. Please retry later.");
 28      }
 29
 30      // Redis or Postgres cannot be reached, or did not answer in time
 31      @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class,
 32              CannotCreateTransactionException.class})
 33      public ResponseEntity<Map<String, String>> handleStoreUnavailable(Exception ex) {
 34          System.err.println("Data store unavailable: " + ex.getMessage());
 35          return unavailable("service_unavailable", "The service is temporarily unavailable. Please retry later.");
 36      }
 37
 38      private ResponseEntity<Map<String, String>> unavailable(String error, String message) {
 39          return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
 40                  .header(HttpHeaders.RETRY_AFTER, "15")
 41                  .body(Map.of("error", error, "message", message));
 42      }
 43
 44
 45      @ExceptionHandler(ClientAlreadyExistsException.class)
 46      public ResponseEntity<Map<String, String>> handleDuplicateClient(ClientAlreadyExistsException ex) {
 47          return ResponseEntity.status(HttpStatus.CONFLICT)
 48                  .body(Map.of("error", "client_already_exists", "message", ex.getMessage()));
 49      }
 50
 51      @ExceptionHandler(MethodArgumentNotValidException.class)
 52      public ResponseEntity<Map<String, String>> handleInvalidRequest(MethodArgumentNotValidException ex) {
 53          String message = ex.getBindingResult().getFieldErrors().stream()
 54                  .map(error -> error.getField() + " " + error.getDefaultMessage())
 55                  .sorted()
 56                  .collect(Collectors.joining("; "));
 57          return ResponseEntity.badRequest()
 58                  .body(Map.of("error", "invalid_request", "message", message));
 59      }
 60  }
```

- **16** `@RestControllerAdvice` handles exceptions from any controller.
- **18-22** Limit reached: **429 Too Many Requests**.
- **24-28** No provider answered: **503**. The real cause is not sent, because it can contain internal URLs.
- **30-36** Redis or Postgres unavailable: **503**.
- **38-42** `Retry-After: 15` tells clients when to try again. A 503 means "retry later"; a 500 means "bug".
- **45-49** Duplicate client name: **409 Conflict**.
- **51-59** Validation failed: **400**, listing the broken fields.
- The auth filters write their own 401s, because filters run before controllers.

---

## 5. Usage tracking

### 5.1 The gateway sends it

**`G/client/CostTrackingClient.java`**
```java
  3  public interface CostTrackingClient {
  4      void logUsage(String clientId, String provider, Integer tokensEstimate, String status);
  5  }
```

**`G/client/impl/CostTrackingClientImpl.java`**
```java
 15  @Component
 16  public class CostTrackingClientImpl implements CostTrackingClient {
 17
 18      private final RestTemplate loadBalancedRestTemplate;
 19
 20      public CostTrackingClientImpl(@Qualifier("loadBalancedRestTemplate") RestTemplate loadBalancedRestTemplate) {
 21          this.loadBalancedRestTemplate = loadBalancedRestTemplate;
 22      }
 23
 24      // Async works here because callers reach this bean through its Spring proxy
 25      @Async
 26      @Override
 27      public void logUsage(String clientId, String provider, Integer tokensEstimate, String status) {
 28          // building the json to send as Request Body
 29          HttpHeaders headers = new HttpHeaders();
 30          headers.setContentType(MediaType.APPLICATION_JSON);
 31
 32          // HashMap, because Map.of rejects the null sent for an unknown token count
 33          Map<String, Object> body = new HashMap<>();
 34          body.put("clientId", clientId);
 35          body.put("provider", provider);
 36          body.put("tokensEstimate", tokensEstimate);
 37          body.put("status", status);
 38
 39          HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
 40
 41          try {
 42              loadBalancedRestTemplate.postForEntity(
 43                      "http://cost-tracking-service/internal/usage",
 44                      entity,
 45                      Void.class
 46              );
 47          } catch (Exception e) {
 48              // The chat response has already gone out, so a failure is only reported
 49              System.err.println("Failed to log usage: " + e.getMessage());
 50          }
 51      }
 52  }
```

- **20** `@Qualifier` picks the load-balanced `RestTemplate`.
- **25** `@Async`: runs on another thread (4.8).
- **29-30** JSON headers.
- **33-37** The body, with the provider's token count. `Map.of` would reject a `null` count, so it is a `HashMap`.
- **41-46** `cost-tracking-service` is not a DNS name you configured here: the load balancer asks Eureka for an instance and substitutes its address.
- **47-50** A failure is only printed, so a logging problem never breaks a chat.

### 5.2 The cost service receives it

**`C/CostTrackingServiceApplication.java`**
```java
  6  @SpringBootApplication
  7  public class CostTrackingServiceApplication {
  8
  9  	public static void main(String[] args) {
 10  		SpringApplication.run(CostTrackingServiceApplication.class, args);
 11  	}
 12
 13  }
```

It starts like the gateway: fetch config, create beans, create `usage_log`, register with Eureka.

**`C/controller/UsageController.java`**
```java
  9  @RestController
 10  public class UsageController {
 11
 12      private final UsageService usageService;
 13
 14      public UsageController(UsageService usageService) {
 15          this.usageService = usageService;
 16      }
 17
 18      @PostMapping("/internal/usage")
 19      public ResponseEntity<Void> logUsage(@RequestBody UsageLogRequestDTO request) {
 20          usageService.logUsage(request);
 21          return ResponseEntity.ok().build();
 22      }
 23
 24      @GetMapping("/usage/{clientId}")
 25      public ResponseEntity<UsageSummaryDTO> getUsage(@PathVariable String clientId) {
 26          return ResponseEntity.ok(usageService.getUsageSummary(clientId));
 27      }
 28  }
```

- `POST /internal/usage` saves a record; `GET /usage/{clientId}` returns a summary. `@PathVariable` takes the value from the URL.
- ⚠️ "internal" is only a name. There is no authentication.

**`C/payload/UsageLogRequestDTO.java`**
```java
  3  public class UsageLogRequestDTO {
  4      private String clientId;
  5      private String provider;
  6      private Integer tokensEstimate;
  7      private String status;
  8
  9      public String getClientId() { return clientId; }
 10      public void setClientId(String clientId) { this.clientId = clientId; }
 11      public String getProvider() { return provider; }
 12      public void setProvider(String provider) { this.provider = provider; }
 13      public Integer getTokensEstimate() { return tokensEstimate; }
 14      public void setTokensEstimate(Integer tokensEstimate) { this.tokensEstimate = tokensEstimate; }
 15      public String getStatus() { return status; }
 16      public void setStatus(String status) { this.status = status; }
 17
 18  }
```

**`C/model/UsageLog.java`**
```java
  8  @Entity
  9  @Table(name = "usage_log")
 10  public class UsageLog {
 11      @Id
 12      @GeneratedValue(strategy = GenerationType.UUID)
 13      private UUID id;
 14
 15      @Column(name = "client_id", nullable = false)
 16      private String clientId;
 17
 18      @Column(nullable = false)
 19      private String provider;
 20
 21      @Column(name = "tokens_estimate")
 22      private Integer tokensEstimate;
 23
 24      @Column(nullable = false)
 25      private String status;
 26
 27      @Column(name = "created_at", nullable = false)
 28      private LocalDateTime createdAt;
 29
 30      public UsageLog() {
 31      }
 32
 33      public UsageLog(String clientId, String provider, Integer tokensEstimate, String status) {
 34          this.clientId = clientId;
 35          this.provider = provider;
 36          this.tokensEstimate = tokensEstimate;
 37          this.status = status;
 38          this.createdAt = LocalDateTime.now();
 39      }
```

The entity for `usage_log`; the rest of the file is getters and setters. `clientId` actually holds the client **name**.

**`C/service/UsageService.java`**
```java
  6  public interface UsageService {
  7      void logUsage(UsageLogRequestDTO request);
  8
  9      UsageSummaryDTO getUsageSummary(String clientId);
 10  }
```

**`C/service/impl/UsageServiceImpl.java`**
```java
 13  @Service
 14  public class UsageServiceImpl implements UsageService {
 15
 16      private final UsageLogRepository usageLogRepository;
 17
 18      public UsageServiceImpl(UsageLogRepository usageLogRepository) {
 19          this.usageLogRepository = usageLogRepository;
 20      }
 21
 22
 23      @Override
 24      public void logUsage(UsageLogRequestDTO request) {
 25          UsageLog log = new UsageLog(
 26                  request.getClientId(),
 27                  request.getProvider(),
 28                  request.getTokensEstimate(),
 29                  request.getStatus()
 30          );
 31          usageLogRepository.save(log);
 32      }
 33
 34      @Override
 35      public UsageSummaryDTO getUsageSummary(String clientId) {
 36          List<UsageLog> logs = usageLogRepository.findByClientId(clientId);
 37          List<String> providers = logs.stream()
 38                  .map(UsageLog::getProvider)
 39                  .distinct()
 40                  .collect(Collectors.toList());
 41          return new UsageSummaryDTO(clientId, logs.size(), providers);
 42      }
 43
 44
 45  }
```

- **24-31** Copy the DTO into an entity and save it.
- **36** `SELECT * FROM usage_log WHERE client_id = ?`
- **37-40** Stream the rows, take each provider, remove duplicates.
- **41** Count and providers. ⚠️ Loading every row just to count will not scale; use SQL `COUNT` and `DISTINCT`.

**`C/repository/UsageLogRepository.java`**
```java
  9  public interface UsageLogRepository extends JpaRepository<UsageLog, UUID> {
 10      List<UsageLog> findByClientId(String clientId);
 11  }
```

**`C/payload/UsageSummaryDTO.java`**
```java
  5  public class UsageSummaryDTO {
  6      private String clientId;
  7      private long totalRequests;
  8      private List<String> providersUsed;
  9
 10      public UsageSummaryDTO(String clientId, long totalRequests, List<String> providersUsed) {
 11          this.clientId = clientId;
 12          this.totalRequests = totalRequests;
 13          this.providersUsed = providersUsed;
 14      }
 15
 16      public String getClientId() { return clientId; }
 17      public long getTotalRequests() { return totalRequests; }
 18      public List<String> getProvidersUsed() { return providersUsed; }
 19  }
```

Example: `GET :8082/usage/demo` → `{"clientId":"demo","totalRequests":3,"providersUsed":["ollama","groq"]}`

---

## 6. When things go wrong

| Situation | What happens | Code |
|---|---|---|
| No or wrong admin secret | 401 `invalid_admin_secret` | `SecurityConfig` 40-45 |
| No `Authorization` header | 401 `missing_api_key` | filter 44-49 |
| Wrong or disabled key | 401 `invalid_api_key` | filter 65-70 |
| Blank or oversized prompt | 400 `invalid_request` | `ChatRequestDTO` 9-10 |
| Client name already used | 409 `client_already_exists` | `AdminController` 38-40 |
| Bucket empty | 429 | controller 35-36 |
| Ollama errors | Groq answers, client sees no error | service 47-50 |
| Ollama keeps failing | breaker opens, Groq used at once | 4.7 |
| Ollama hangs | times out after 25 s, then Groq answers | 2.7 |
| Both providers fail | logged as `none`/`failed`, 503 | service 52-53 |
| Redis down | 503, requests are refused (fails closed) | handler 31-36 |
| Postgres down | 503 after about 5 s | filter 57-63 |
| Cost service down | chat succeeds, ⚠️ record lost | `CostTrackingClientImpl` 47-50 |

---

## 7. Supporting files

### 7.1 Maven (`pom.xml`)
The parent `spring-boot-starter-parent` 4.1.0 fixes library versions; the `spring-cloud-dependencies` import does the same for Spring Cloud. A **starter** is a bundle of related libraries.

| Gateway dependency | Gives you |
|---|---|
| `starter-web` | REST controllers, Tomcat, JSON |
| `starter-security` | Filter chain |
| `starter-data-jpa` + `postgresql` | Entities, repositories, driver |
| `starter-data-redis` | `RedisTemplate` |
| `circuitbreaker-resilience4j` | `@CircuitBreaker` |
| `netflix-eureka-client` | Registration and load balancing |
| `starter-config` | Reading from Config Server |
| `starter-validation` | `@Valid`, `@NotBlank` and similar |
| `starter-actuator` | `/actuator/health` |
| `starter-test` | JUnit (tests only) |
| `spring-boot-testcontainers`, `testcontainers-postgresql` | Real Postgres and Redis in throwaway containers (tests only) |

The cost service has web, JPA, Postgres, config and Eureka. The Eureka and Config servers each have their server starter.

`mvnw` and `mvnw.cmd` are generated scripts that download the right Maven version.

The gateway has 53 tests: unit tests for hashing and provider order, full HTTP tests against real Postgres and Redis (Testcontainers) with faked providers, failover and breaker tests against a local fake provider that can hang or fail, and admin security tests. `ConcurrentRateLimitTest` sends 30 requests at once and checks that exactly 5 succeed. The cost service has 5 tests against real Postgres; Eureka and Config Server have a startup test each. The gateway and cost service tests need Docker running.

GitHub Actions (`.github/workflows/ci.yml`) runs all of them on every push, one parallel job per service, and checks that the Docker images build.

### 7.2 `TokenBucket`: unused

**`G/model/TokenBucket.java`**
```java
  3  public class TokenBucket {
  4      private double tokens;
  5      private final double capacity;
  6      private final double refillRatePerSecond;
  7      private long lastRefillTimestamp;
  8
  9      public TokenBucket(double capacity, double refillRatePerSecond) {
 10          this.capacity = capacity;
 11          this.tokens = capacity;
 12          this.refillRatePerSecond = refillRatePerSecond;
 13          this.lastRefillTimestamp = System.currentTimeMillis();
 14      }
 15
 16      public synchronized boolean tryConsume() {
 17          refill();
 18          if(tokens >= 1) {
 19              tokens -= 1;
 20              return true;
 21          }
 22          return false;
 23      }
 24
 25      private void refill() {
 26          long now = System.currentTimeMillis();
 27          double secondsElapsed = (now - lastRefillTimestamp) / 1000.0;
 28          double tokensToAdd = secondsElapsed * refillRatePerSecond;
 29          tokens = Math.min(capacity, tokens + tokensToAdd); // prevent the overflow condition
 30          lastRefillTimestamp = now;
 31      }
 32  }
```

An in-memory version of the same algorithm. `synchronized` protects it between threads of **one** JVM only, so three gateways would each keep their own count. That is why the Redis version exists. It is a good story to tell, then delete the file.

### 7.3 Load test

**`load-test/k6-script.js`**
```javascript
  1  import http from 'k6/http';
  2  import { check } from 'k6';
  3
  4  const API_KEY = __ENV.API_KEY;
  5
  6  export const options = { vus: 10, duration: '10s' };
  7
  8  export default function () {
  9    const res = http.post(
 10      'http://localhost/v1/chat',
 11      JSON.stringify({ prompt: 'hi' }),
 12      { headers: { 'Content-Type': 'application/json', 'Authorization': `Bearer ${API_KEY}` } }
 13    );
 14    check(res, { 'status is 200 or 429': (r) => r.status === 200 || r.status === 429 });
 15  }
```

10 virtual users for 10 seconds with one key. ⚠️ It passes if every reply is 200 **or** 429, so it does not prove the limit is correct.

### 7.4 `demo.sh` and Postman
`demo.sh` reads `ADMIN_SECRET` from `.env`, creates a key under a new client name, sends chats, triggers the limit and reads usage. The Postman collection has the same requests; set its `adminSecret` variable first.

---

## 8. Interview questions

**Why a gateway at all?** So each app does not repeat auth, limits, failover and usage tracking, and provider keys stay in one place.

**Why token bucket?** It allows short bursts while limiting the average. A fixed window lets a client send double at the boundary between two windows.

**Why Redis, not memory?** Three instances must share one count.

**What if two requests arrive at the same moment?** The Lua script runs atomically, so one reads the other's result.

**Why keys hashed with SHA-256?** See 3.5.

**Retry vs circuit breaker vs fallback?** Retry tries the same thing again. A breaker stops calling something that keeps failing. Fallback uses something else. This project has the last two, no retry.

**Why Eureka if Nginx lists the gateways by hand?** Only the gateway → cost service call uses discovery. In Kubernetes, built-in service discovery could replace Eureka.

**Why a separate cost service?** So it can fail or scale independently. To be honest about it: today both share one database. The call runs in the background, so a slow cost service does not slow down chats.

**Is it stateless?** No server sessions; shared state is in Postgres and Redis. The exception is circuit breaker state, which is per instance.

**How would you scale to 10× traffic?** Add connection pooling for provider calls, cache key lookups, enable virtual threads, add gateway instances, then look at Redis and Postgres.

**What would you improve?** (Have this ready.) "Metrics and proper logging, Flyway instead of Hibernate changing the schema, key expiry and revocation, and a queue so usage records survive a cost service outage."

**Tell me about a bug you found.** `@Async` self-invocation (4.8) is a strong answer, and there is a test for it. Another: with Postgres down, chat returned a 500 after 31 s even though a 503 handler existed, because the key lookup runs in a filter that the handler does not cover (4.2).

**Why ignore some errors in the breaker?** See `RejectedRequestPredicate` in 4.7.

**What should you not claim?** Cost in money (only tokens are recorded), guaranteed usage records, that the k6 script proves the limiter (`RateLimitTest` and `ConcurrentRateLimitTest` do that), or a live Groq failover until you have run one.

---

## 9. Cheat sheet

- **Ports:** Nginx 80 · gateway 8081 · cost 8082 · Eureka 8761 · Config 8888 · Redis 6379 · Postgres 5432 · gateway health 9081 (only 80 is public; 8761 and 8082 are for this machine only)
- **Flow:** Nginx → filter (hash, Postgres) → controller → Redis Lua → service → Ollama, else Groq → cost service → response
- **Limits:** capacity per key (default 5), refill about 1 per minute
- **Breaker:** 5-call window, 50%, 15 s open, 2 trial calls; 400, 413 and 422 do not count
- **Timeouts:** provider 2 s connect, 25 s read · cost service 2 s and 3 s · Redis 2 s · database connection 5 s · Nginx 70 s
- **Tables:** `api_keys`, `usage_log`
- **Endpoints:** `POST /admin/keys`, `POST /v1/chat`, `POST /internal/usage`, `GET /usage/{clientId}`
- **Status codes:** 200, 400, 401, 409, 429, 503
- **Patterns:** layered architecture, dependency injection, repository, DTO, strategy, filter chain, circuit breaker, service discovery, central configuration

**Practise:** close this file, draw the flow on paper, and explain each arrow aloud. Then explain the Lua script and the failover loop line by line, since those are the most likely deep questions.
