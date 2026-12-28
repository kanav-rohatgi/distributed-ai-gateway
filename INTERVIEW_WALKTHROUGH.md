# Interview Walkthrough: Distributed AI Gateway

The project in execution order, with the real code and what each part does. Code is from commit `9f636e8` plus your uncommitted `SecurityConfig` import fix. Line numbers are the real ones.

⚠️ marks a place where the code does **not** do what it appears to. Do not claim these in an interview. Runtime behaviour described here is what the code and frameworks should do; the stack has not been run while writing this.

**Contents:** 1 Pitch · 2 Startup · 3 Creating a key · 4 A chat request · 5 Usage tracking · 6 Failures · 7 Supporting files · 8 Interview questions · 9 Cheat sheet

Short names: `G/` = `gateway-service/src/main/java/com/ai/gateway_service/`, `C/` = `cost-tracking-service/src/main/java/com/ai/cost_tracking_service/`.

---

## 1. The project in 60 seconds

> "It's an LLM gateway built as Spring Boot microservices. Clients send a prompt to one endpoint with an API key. Nginx spreads requests across three gateway instances. Each one checks the key against a SHA-256 hash in Postgres, then applies a token-bucket rate limit stored in Redis, using a Lua script so the three instances can't spend the same token twice. It calls a local Ollama model first and falls back to Groq if that fails, with a Resilience4j circuit breaker on each. Usage goes to a separate cost-tracking service found through Eureka, and configuration comes from a Spring Cloud Config Server."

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
  3      image: redis:latest
  4      ports:
  5        - "6379:6379"
  6      networks:
  7        - gateway-net
  8
  9    postgres:
 10      image: postgres:latest
 11      environment:
 12        POSTGRES_USER: postgres
 13        POSTGRES_PASSWORD: kanav007
 14        POSTGRES_DB: cost_tracking
 15      ports:
 16        - "5432:5432"
 17      healthcheck:
 18        test: ["CMD-SHELL", "pg_isready -U postgres"]
 19        interval: 5s
 20        timeout: 5s
 21        retries: 10
 22      networks:
 23        - gateway-net
```

- **1** `services:` each entry becomes one container.
- **2-7** Redis from the stock image. `"6379:6379"` is *host:container*, so it is reachable from your laptop too. All containers join `gateway-net`, where they find each other by service name.
- **9-16** Postgres. These variables create the user, password and the `cost_tracking` database on first start.
- **17-21** Healthcheck: `pg_isready` every 5 s, up to 10 tries. Others can wait for "healthy", not just "started".

**`docker-compose.yml`**
```yaml
 25    eureka-server:
 26      build: ./eureka-server
 27      ports:
 28        - "8761:8761"
 29      healthcheck:
 30        test: ["CMD", "wget", "--spider", "-q", "http://localhost:8761/actuator/health"]
 31        interval: 5s
 32        timeout: 5s
 33        retries: 15
 34        start_period: 20s
 35      networks:
 36        - gateway-net
 37
 38    config-server:
 39      build:
 40        context: .
 41        dockerfile: config-server/Dockerfile
 42      restart: on-failure
 43      ports:
 44        - "8888:8888"
 45      volumes:
 46        - ./config-repo:/config-repo:ro
 47      environment:
 48        SPRING_CLOUD_CONFIG_SERVER_NATIVE_SEARCH_LOCATIONS: file:///config-repo
 49        EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://eureka-server:8761/eureka
 50      healthcheck:
 51        test: ["CMD", "wget", "--spider", "-q", "http://localhost:8888/actuator/health"]
 52        interval: 5s
 53        timeout: 5s
 54        retries: 15
 55        start_period: 20s
 56      depends_on:
 57        eureka-server:
 58          condition: service_healthy
 59      networks:
 60        - gateway-net
```

- **25-28** Eureka is built from `./eureka-server/Dockerfile`.
- **29-34** Healthy once `/actuator/health` answers. `start_period` gives the JVM 20 s before failures count.
- **38-41** Config Server builds with the **repo root** as context, because its image also copies `config-repo/`.
- **42** `restart: on-failure` restarts it if it crashes.
- **45-46** Mounts `config-repo` read-only, so YAML edits need a restart but no rebuild.
- **48** Env var overriding the hard-coded Mac path in its `application.yaml`.
- **49** Tells it where Eureka is. Inside Docker, `localhost` means the container itself.
- **56-58** Starts only after Eureka is healthy.

**`docker-compose.yml`**
```yaml
 62    cost-tracking-service:
 63      build: ./cost-tracking-service
 64      restart: on-failure
 65      ports:
 66        - "8082:8082"
 67      environment:
 68        SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/cost_tracking
 69        EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://eureka-server:8761/eureka
 70        LLM_PROVIDER_OLLAMA_BASE_URL: http://host.docker.internal:11434/v1/chat/completions
 71        GROQ_API_KEY: ${GROQ_API_KEY:?GROQ_API_KEY is not set}
 72      depends_on:
 73        postgres:
 74          condition: service_healthy
 75        eureka-server:
 76          condition: service_healthy
 77        config-server:
 78          condition: service_healthy
 79      networks:
 80        - gateway-net
 81
 82    gateway-1:
 83      build: ./gateway-service
 84      restart: on-failure
 85      environment:
 86        SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/cost_tracking
 87        SPRING_DATA_REDIS_HOST: redis
 88        SPRING_DATA_REDIS_PORT: 6379
 89        EUREKA_CLIENT_SERVICEURL_DEFAULTZONE: http://eureka-server:8761/eureka
 90        GROQ_API_KEY: ${GROQ_API_KEY:?GROQ_API_KEY is not set}
 91        LLM_PROVIDER_OLLAMA_BASE_URL: http://host.docker.internal:11434/v1/chat/completions
 92      depends_on:
 93        redis:
 94          condition: service_started
 95        postgres:
 96          condition: service_healthy
 97        eureka-server:
 98          condition: service_healthy
 99        config-server:
100          condition: service_healthy
101        cost-tracking-service:
102          condition: service_started
103      networks:
104        - gateway-net
```

- **62-66** Cost service, published on 8082. ⚠️ Its API has no authentication.
- **68-69** Database URL and Eureka address, using container names.
- **70-71** LLM variables it never uses. `${GROQ_API_KEY:?...}` aborts compose if the variable is unset.
- **72-78** Waits for Postgres, Eureka and Config.
- **82-91** A gateway. No `ports`, so it is reachable only through Nginx. Line 90 passes your Groq key in; line 91 points at Ollama **on your laptop** (`host.docker.internal`).
- **92-102** Startup order for the gateway.

`gateway-2` and `gateway-3` (lines 106-152) are identical copies.

**`docker-compose.yml`**
```yaml
154    nginx:
155      image: nginx:latest
156      ports:
157        - "80:80"
158      volumes:
159        - ./nginx/nginx.conf:/etc/nginx/nginx.conf:ro
160      depends_on:
161        - gateway-1
162        - gateway-2
163        - gateway-3
164      networks:
165        - gateway-net
166
167  networks:
168    gateway-net:
169      driver: bridge
```

- Nginx is the only public entrance for chat (port 80). Its config file is mounted in.
- `depends_on` here waits for the gateways to *start*, not to be ready, so early requests can get 502.
- **167-169** A private bridge network.

### 2.2 Dockerfiles

**`gateway-service/Dockerfile`**
```dockerfile
  1  FROM eclipse-temurin:21-jre-alpine
  2  WORKDIR /app
  3  COPY target/gateway-service-0.0.1-SNAPSHOT.jar app.jar
  4  EXPOSE 8081
  5  ENTRYPOINT ["java", "-jar", "app.jar"]
```

1. Base image with a Java 21 runtime on small Alpine Linux.
2. Working directory `/app`.
3. Copies the jar **you built beforehand**. ⚠️ Docker does not compile anything, so an old jar means old code.
4. Documents the port (does not publish it).
5. The command the container runs: `java -jar app.jar`, which leads to `main`.

The other services are the same. Config Server's also copies `config-repo` into the image (line 4):

**`config-server/Dockerfile`**
```dockerfile
  1  FROM eclipse-temurin:21-jre-alpine
  2  WORKDIR /app
  3  COPY config-server/target/config-server-0.0.1-SNAPSHOT.jar app.jar
  4  COPY config-repo /config-repo
  5  EXPOSE 8888
  6  ENTRYPOINT ["java", "-jar", "app.jar"]
```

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
 35      password: kanav007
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
  5      password: kanav007
  6    jpa:
  7      hibernate:
  8        ddl-auto: update
  9      show-sql: true
```

⚠️ The database password is committed to git.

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
 17    data:
 18      redis:
 19        host: localhost
 20        port: 6379
 21
 22  eureka:
 23    client:
 24      service-url:
 25        defaultZone: http://localhost:8761/eureka
 26    instance:
 27      prefer-ip-address: true
```

- **1-2** Port 8081.
- **4-6** The name is used to ask for config and to register in Eureka.
- **7-8** "Before creating beans, fetch my config from this server."
- **9-16** Retry settings; `fail-fast: true` means stop if config cannot be fetched (Docker then restarts it).
- **17-20** Redis defaults, overridden to `redis`.
- **22-27** Eureka address; register by IP rather than hostname.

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

`@EnableAsync` lets `@Async` methods run on another thread (⚠️ see 4.8).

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
  8  @Configuration
  9  public class RestTemplateConfig {
 10
 11      @Bean
 12      public RestTemplate restTemplate() {
 13          return new RestTemplate();
 14      }
 15
 16      @Bean
 17      @LoadBalanced
 18      public RestTemplate loadBalancedRestTemplate() {
 19          return new RestTemplate();
 20      }
 21  }
```

- `RestTemplate` makes outgoing HTTP calls. There are two:
  - the plain one, for Ollama and Groq (real URLs);
  - the `@LoadBalanced` one, where the host in a URL is a **service name** looked up in Eureka.
- With two beans of one type, Spring chooses by constructor parameter name (`restTemplate`) or by `@Qualifier`.
- ⚠️ No timeouts are set on either.

### 2.8 Security setup

**`G/security/SecurityConfig.java`**
```java
 16  @Configuration
 17  @EnableWebSecurity
 18  public class SecurityConfig {
 19
 20      private final ApiKeyAuthFilter apiKeyAuthFilter;
 21
 22      public SecurityConfig(ApiKeyAuthFilter apiKeyAuthFilter) {
 23          this.apiKeyAuthFilter = apiKeyAuthFilter;
 24      }
 25
 26      @Bean
 27      public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
 28          http
 29                  .cors(cors -> cors.configurationSource(corsConfigurationSource()))
 30                  .csrf(csrf -> csrf.disable())
 31                  .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
 32                  .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
 33                  .addFilterBefore(apiKeyAuthFilter, UsernamePasswordAuthenticationFilter.class);
 34          return http.build();
 35      }
```

- **16-17** A configuration class that switches on Spring Security.
- **20-24** Constructor injection of your auth filter.
- **26-27** The `SecurityFilterChain` is the list of filters every request passes before reaching a controller.
- **29** Apply the CORS rules below.
- **30** CSRF off. CSRF attacks rely on browsers sending cookies automatically; this API uses a header the caller must add.
- **31** `STATELESS`: no server session, so any gateway can serve any request.
- **32** `permitAll()`: Spring Security itself blocks nothing. **Your filter does all the authentication.**
- **33** Put your filter before the username/password filter's position.

**`G/security/SecurityConfig.java`**
```java
 37      @Bean
 38      public CorsConfigurationSource corsConfigurationSource() {
 39          CorsConfiguration configuration = new CorsConfiguration();
 40          configuration.setAllowedOrigins(List.of(
 41                  "http://localhost:5500",
 42                  "http://127.0.0.1:5500"
 43          ));
 44          configuration.setAllowedMethods(List.of(
 45                  "GET",
 46                  "POST",
 47                  "PUT",
 48                  "DELETE",
 49                  "OPTIONS"
 50          ));
 51          configuration.setAllowedHeaders(List.of(
 52                  "Authorization",
 53                  "Content-Type"
 54          ));
 55          configuration.setAllowCredentials(false);
 56          UrlBasedCorsConfigurationSource source =
 57                  new UrlBasedCorsConfigurationSource();
 58          source.registerCorsConfiguration("/**", configuration);
 59          return source;
 60      }
 61  }
```

CORS controls which **browser** pages may call the API: here only a page on port 5500, with the listed methods and headers, no cookies, on every path. It does not stop `curl` or other servers.

---

## 3. Request 1: creating an API key

```
curl -X POST http://localhost/admin/keys -d '{"clientName":"demo","rateLimitCapacity":5}' -H "Content-Type: application/json"
```

Path: Nginx → security filter chain → `AdminController` → Postgres.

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
 13              proxy_set_header Host $host;
 14              proxy_set_header X-Real-IP $remote_addr;
 15          }
 16      }
 17  }
```

- **2** Required block; defaults are fine.
- **4-8** The group of three gateways. With nothing else specified, Nginx uses **round robin**.
- **9-11** Listen on 80 and match every path.
- **12** Forward to the group.
- **13-14** Pass along the original host and client IP.
- Note: this list is static. Nginx does not ask Eureka.

### 3.2 The filter lets `/admin` through

`ApiKeyAuthFilter` (4.2) sees a path starting with `/admin` and passes it on with no check. ⚠️ **Anyone can create keys.**

### 3.3 The request body

**`G/payloads/GenerateKeyRequestDTO.java`**
```java
  3  public class GenerateKeyRequestDTO {
  4      private String clientName;
  5      private Double rateLimitCapacity;
  6
  7      public String getClientName() { return clientName; }
  8      public void setClientName(String clientName) { this.clientName = clientName; }
  9      public Double getRateLimitCapacity() { return rateLimitCapacity; }
 10      public void setRateLimitCapacity(Double rateLimitCapacity) { this.rateLimitCapacity = rateLimitCapacity; }
 11  }
```

A DTO is a plain class for data crossing the API. Jackson (the JSON library) creates it and calls the setters.

### 3.4 The controller

**`G/controller/AdminController.java`**
```java
 17  @RestController
 18  @RequestMapping("/admin")
 19  public class AdminController {
 20      private final ApiKeyRepository apiKeyRepository;
 21      private final ApiKeyHasher apiKeyHasher;
 22
 23      public AdminController(ApiKeyRepository apiKeyRepository, ApiKeyHasher apiKeyHasher) {
 24          this.apiKeyRepository = apiKeyRepository;
 25          this.apiKeyHasher = apiKeyHasher;
 26      }
 27
 28      @PostMapping("/keys")
 29      public ResponseEntity<Map<String, String>> generateKey(@RequestBody GenerateKeyRequestDTO request) {
 30          SecureRandom random = new SecureRandom();
 31          byte[] randomBytes = new byte[32];
 32          random.nextBytes(randomBytes);
 33          String rawKey = "sk-" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
 34
 35          String hashed = apiKeyHasher.hash(rawKey);
 36
 37          ApiKey apiKey = new ApiKey(
 38                  request.getClientName(),
 39                  hashed,
 40                  request.getRateLimitCapacity() != null ? request.getRateLimitCapacity() : 5.0
 41          );
 42          apiKeyRepository.save(apiKey);
 43
 44          // Raw key is returned ONLY here once, it's never retrievable again
 45          return ResponseEntity.ok(Map.of("apiKey", rawKey, "clientName", request.getClientName()));
 46      }
 47  }
```

- **17-18** `@RestController`: return values are written as JSON. All paths start with `/admin`.
- **20-26** The repository and hasher are injected.
- **28-29** Handles `POST /admin/keys`; `@RequestBody` converts the JSON into the DTO.
- **30-32** 32 random bytes from `SecureRandom`, which is unpredictable, unlike `Random`.
- **33** Encode as URL-safe text and prefix `sk-`.
- **35** Hash it.
- **37-41** Build the entity; capacity defaults to 5.
- **42** Insert the row.
- **45** Return the raw key. It is never stored, so this is the only time you can see it.
- ⚠️ No validation: a missing `clientName` ends in a 500, and names need not be unique.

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
  9  @Table(name = "api_keys")
 10  public class ApiKey {
 11      @Id
 12      @GeneratedValue(strategy = GenerationType.UUID)
 13      private UUID id;
 14
 15      @Column(name = "client_name", nullable = false)
 16      private String clientName;
 17
 18      @Column(name = "hashed_key", nullable = false, unique = true)
 19      private String hashedKey;
 20
 21      @Column(name = "rate_limit_capacity", nullable = false)
 22      private Double rateLimitCapacity = 5.0;
 23
 24      @Column(nullable = false)
 25      private boolean active = true;
 26
 27      @Column(name = "created_at", nullable = false)
 28      private LocalDateTime createdAt = LocalDateTime.now();
 29
 30      public ApiKey() {}
 31
 32      public ApiKey(String clientName, String hashedKey, Double rateLimitCapacity) {
 33          this.clientName = clientName;
 34          this.hashedKey = hashedKey;
 35          this.rateLimitCapacity = rateLimitCapacity;
 36      }
```

- **8-9** `@Entity`: this class maps to the table `api_keys`.
- **11-13** Primary key, a generated UUID.
- **15-28** Columns. `hashed_key` is unique, which also gives it an index. `active` allows disabling a key. The last two fields have defaults.
- **30** JPA requires a no-argument constructor.
- **32-36** The constructor the controller uses.
- The rest of the file is getters and setters.

**`G/repository/ApiKeyRepository.java`**
```java
  9  public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {
 10      Optional<ApiKey> findByHashedKeyAndActiveTrue(String hashedKey);
 11  }
```

You write only an interface. Spring Data generates the implementation: `JpaRepository` gives `save`, `findById` and so on, and the method **name** `findByHashedKeyAndActiveTrue` becomes a query.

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
 19  @Component
 20  public class ApiKeyAuthFilter extends OncePerRequestFilter {
 21
 22      private final ApiKeyRepository apiKeyRepository;
 23      private final ApiKeyHasher apiKeyHasher;
 24
 25      public ApiKeyAuthFilter(ApiKeyRepository apiKeyRepository, ApiKeyHasher apiKeyHasher) {
 26          this.apiKeyRepository = apiKeyRepository;
 27          this.apiKeyHasher = apiKeyHasher;
 28      }
 29
 30      @Override
 31      protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
 32          String path = request.getRequestURI(); // path = /admin.. or /v1..
 33
 34          if (request.getMethod().equalsIgnoreCase("OPTIONS")) {
 35              filterChain.doFilter(request, response);
 36              return;
 37          }
 38
 39          if(path.startsWith("/admin")) {
 40              filterChain.doFilter(request, response);
 41              return;
 42          }
```

- **19-20** A bean extending `OncePerRequestFilter`, so it runs once per request.
- **22-28** Needs the repository and hasher.
- **30-31** Called for each request. `filterChain.doFilter` means "continue"; returning without it stops the request.
- **34-37** `OPTIONS` is the browser's CORS preflight, which carries no key.
- **39-42** ⚠️ Every `/admin` path skips authentication.

**`G/security/ApiKeyAuthFilter.java`**
```java
 44          String authHeader = request.getHeader("Authorization");
 45          if(authHeader == null || !authHeader.startsWith("Bearer ")) {
 46              response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
 47              response.setContentType("application/json");
 48              response.getWriter().write("{\"error\":\"missing_api_key\",\"message\":\"Authorization: Bearer <key> header required\"}");
 49              return;
 50          }
 51
 52          String rawKey = authHeader.substring(7);
 53          String hashedKey = apiKeyHasher.hash(rawKey);
 54
 55          Optional<ApiKey> apiKeyOpt = apiKeyRepository.findByHashedKeyAndActiveTrue(hashedKey);
 56
 57          if (apiKeyOpt.isEmpty()) {
 58              response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
 59              response.setContentType("application/json");
 60              response.getWriter().write("{\"error\":\"invalid_api_key\",\"message\":\"API key is invalid or inactive\"}");
 61              return;
 62          }
 63          ApiKey apiKey = apiKeyOpt.get();
```

- **44-50** No header, or not starting with `Bearer `: write 401 JSON and stop.
- **52** Drop the first 7 characters (`"Bearer "`).
- **53-55** Hash what was sent and look for an active key with that hash. **A database query on every request.**
- **57-62** Not found: 401.
- **63** Take the entity out of the `Optional` (a box that may be empty).

**`G/security/ApiKeyAuthFilter.java`**
```java
 65          // Attach the verified client identity to the request so downstream code (controller) can use it
 66          request.setAttribute("clientId", apiKey.getClientName());
 67          request.setAttribute("rateLimitCapacity", apiKey.getRateLimitCapacity());
 68
 69          UsernamePasswordAuthenticationToken authToken =
 70                  new UsernamePasswordAuthenticationToken(apiKey.getClientName(), null, List.of());
 71          SecurityContextHolder.getContext().setAuthentication(authToken);
 72
 73          filterChain.doFilter(request, response);
 74      }
 75  }
```

- **66-67** Attach the identity and capacity to this request for later code. ⚠️ `rateLimitCapacity` is set here and **never read**.
- **69-71** Tell Spring Security who this is. The three-argument constructor marks the token as authenticated; `List.of()` means no roles.
- **73** Continue to the controller.

### 4.3 The controller

**`G/payloads/ChatRequestDTO.java`**
```java
  3  public class ChatRequestDTO {
  4      private String prompt;
  5
  6      public String getPrompt() { return prompt; }
  7      public void setPrompt(String prompt) { this.prompt = prompt; }
  8  }
```

**`G/controller/ChatController.java`**
```java
 13  @RestController
 14  @RequestMapping("/v1")
 15  public class ChatController {
 16
 17      private final ChatService chatService;
 18      private final RateLimiterService rateLimiterService;
 19
 20      public ChatController(ChatService chatService, RateLimiterService rateLimiterService) {
 21          this.chatService = chatService;
 22          this.rateLimiterService = rateLimiterService;
 23      }
 24
 25      @PostMapping("/chat")
 26      public ResponseEntity<ChatResponseDTO> chat(
 27              @RequestBody ChatRequestDTO request,
 28              HttpServletRequest httpRequest) {
 29
 30          String clientId = (String) httpRequest.getAttribute("clientId");
 31
 32          // Rate limiting
 33          if(!rateLimiterService.allowRequest(clientId)) {
 34              throw new RateLimitExceededException("Rate limit exceeded for client: " + clientId);
 35          }
 36          // handling request
 37          return ResponseEntity.ok(chatService.handleChat(request, clientId));
 38      }
 39  }
```

- **13-15** Handles paths under `/v1`.
- **17-23** Depends on two **interfaces**, so implementations can be swapped or mocked.
- **25-28** `POST /v1/chat`; receives the JSON body and the raw request.
- **30** Read the identity the filter stored. It comes from the key, so the client cannot fake it.
- **33-35** Ask the limiter **before** doing expensive work; throw if refused.
- **37** 200 with whatever the service returns.

### 4.4 Rate limiter: service layer

**`G/service/RateLimiterService.java`**
```java
  3  public interface RateLimiterService {
  4      public boolean allowRequest(String clientId);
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
 18      public boolean allowRequest(String clientId) {
 19          return rateLimiterRedisRepository.tryConsume(clientId);
 20      }
 21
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
 15      @Value("${ratelimit.capacity}")
 16      private double capacity;
 17
 18      @Value("${ratelimit.refill-rate-per-second}")
 19      private double refillRatePerSecond;
 20
 21      public RateLimiterRedisRepository(RedisTemplate<String, String> redisTemplate,
 22                                        DefaultRedisScript<Long> tokenBucketScript) {
 23          this.redisTemplate = redisTemplate;
 24          this.tokenBucketScript = tokenBucketScript;
 25      }
 26
 27      public boolean tryConsume(String clientId) {
 28          String tokensKey = "ratelimit:" + clientId + ":tokens";
 29          String lastRefillKey = "ratelimit:" + clientId + ":lastRefill";
 30
 31          Long result = redisTemplate.execute(
 32                  tokenBucketScript,
 33                  List.of(tokensKey, lastRefillKey),
 34                  String.valueOf(capacity),
 35                  String.valueOf(refillRatePerSecond),
 36                  String.valueOf(System.currentTimeMillis())
 37          );
 38
 39          return result != null && result == 1L; // if both true, return true;
 40      }
 41  }
```

- **10** `@Repository`: a data-access bean.
- **15-19** `@Value` injects settings. ⚠️ One global `capacity` for every client; the per-key value is ignored.
- **27-29** Two Redis keys per client.
- **31-37** Run the script. The list becomes `KEYS`, the remaining strings `ARGV`. Spring sends the script's SHA first (`EVALSHA`) and the full text only if Redis does not have it.
- **39** Allowed only if the script returned 1.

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
 15  @Service
 16  public class ChatServiceImpl implements ChatService {
 17      private final List<LlmProviderClient> providerClient;
 18      private final CostTrackingClient costTrackingClient;
 19
 20      @Value("${llm.provider.primary}")
 21      private String primaryProviderName;
 22
 23      public ChatServiceImpl(List<LlmProviderClient> providerClients, CostTrackingClient costTrackingClient) {
 24          this.providerClient = providerClients;
 25          this.costTrackingClient = costTrackingClient;
 26      }
 27
 28      @Override
 29      public ChatResponseDTO handleChat(ChatRequestDTO request) {
 30          return handleChat(request, "anonymous");
 31      }
```

- **17** Spring injects **every** `LlmProviderClient` bean into this list.
- **20-21** `primary` = `ollama`.
- **28-31** An overload for anonymous use. Nothing calls it.

**`G/service/impl/ChatServiceImpl.java`**
```java
 33      @Override
 34      public ChatResponseDTO handleChat(ChatRequestDTO request, String clientId) {
 35          // Order providers so the configured primary is tried first
 36          List<LlmProviderClient> orderedClients = providerClient.stream()
 37                  .sorted(Comparator.comparing(c -> !c.getProviderName().equals(primaryProviderName))).toList();
 38
 39          RuntimeException lastFailure = null;
 40
 41          for (LlmProviderClient client : orderedClients) {
 42              try {
 43                  String result = client.sendPrompt(request.getPrompt());
 44                  logUsageAsync(clientId, client.getProviderName(), "success");
 45                  return new ChatResponseDTO(result, client.getProviderName());
 46              } catch (Exception e) {
 47                  System.err.println("Provider [" + client.getProviderName() + "] failed: " + e.getMessage());
 48                  lastFailure = new RuntimeException(e);
 49              }
 50          }
 51          logUsageAsync(clientId, "none", "failed");
 52          throw new RuntimeException("All providers failed", lastFailure);
 53      }
```

- **36-37** Sort by "is this **not** the primary?". `false` sorts before `true`, so the primary comes first.
- **39** Remember the last error.
- **41** Try each provider in turn.
- **43** Send the prompt.
- **44-45** Success: log usage and return the answer with the provider's name.
- **46-49** Any failure: print it and move on. **This loop is the failover.**
- **51-52** All failed: log it and throw. The client gets a 500.

**The provider interface** (the Strategy pattern: same operation, interchangeable implementations):

**`G/client/LlmProviderClient.java`**
```java
  3  public interface LlmProviderClient {
  4
  5      String sendPrompt(String prompt);
  6
  7      String getProviderName();
  8  }
```

**`G/client/impl/OllamaProviderClient.java`**
```java
 17  @Component
 18  public class OllamaProviderClient implements LlmProviderClient {
 19      private final RestTemplate restTemplate;
 20
 21      @Value("${llm.provider.ollama.base-url}")
 22      private String baseUrl;
 23
 24      @Value("${llm.provider.ollama.model}")
 25      private String model;
 26
 27      public OllamaProviderClient(RestTemplate restTemplate) {
 28          this.restTemplate = restTemplate;
 29      }
 30
 31      @Override
 32      @CircuitBreaker(name = "ollama")
 33      public String sendPrompt(String prompt) {
 34          HttpHeaders headers = new HttpHeaders();
 35          headers.setContentType(MediaType.APPLICATION_JSON);
 36
 37          // Building the json to send to ollama
 38          Map<String, Object> body = Map.of(
 39                  "model", model,
 40                  "messages", List.of(Map.of("role", "user", "content", prompt))
 41          );
 42
 43          // bundles the body and header
 44          HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
 45
 46          ResponseEntity<OllamaChatResponse> response =
 47                  restTemplate.postForEntity(baseUrl, entity, OllamaChatResponse.class);
 48
 49          return response.getBody()
 50                  .getChoices()
 51                  .get(0)
 52                  .getMessage()
 53                  .getContent();
 54
 55      }
 56
 57      @Override
 58      public String getProviderName() {
 59          return "ollama";
 60      }
 61
 62  }
```

- **19-29** The shared `RestTemplate`, plus URL and model from config.
- **32** `@CircuitBreaker(name = "ollama")` wraps the method using the settings with that name.
- **34-35** JSON request headers.
- **38-41** Body in the OpenAI chat format. `Map.of` rejects `null`, so a missing prompt throws here (⚠️ and should count as a provider failure).
- **44** Body plus headers.
- **46-47** POST, and convert the JSON reply into `OllamaChatResponse`. A 4xx or 5xx status throws.
- **49-53** Return `choices[0].message.content`.
- **57-60** The name used for sorting and in the response.

**`G/payloads/OllamaChatResponse.java`**
```java
  5  public class OllamaChatResponse {
  6      private List<Choice> choices;
  7
  8      public static class Choice {
  9          private Message message;
 10          public Message getMessage() { return message; }
 11          public void setMessage(Message message) { this.message = message; }
 12      }
 13
 14      public static class Message {
 15          private String content;
 16          public String getContent() { return content; }
 17          public void setContent(String content) { this.content = content; }
 18      }
 19
 20      public List<Choice> getChoices() { return choices; }
 21      public void setChoices(List<Choice> choices) { this.choices = choices; }
 22  }
```

It mirrors only the parts of `{"choices":[{"message":{"content":"..."}}]}` that are needed; other fields are ignored. That includes `usage`, which holds the token counts.

**`G/client/impl/GroqProviderClient.java`**
```java
 17  @Component
 18  public class GroqProviderClient implements LlmProviderClient {
 19      private final RestTemplate restTemplate;
 20
 21      @Value("${llm.provider.groq.api-key}")
 22      private String apiKey;
 23
 24      @Value("${llm.provider.groq.base-url}")
 25      private String baseUrl;
 26
 27      @Value("${llm.provider.groq.model}")
 28      private String model;
 29
 30      public GroqProviderClient(RestTemplate restTemplate) {
 31          this.restTemplate = restTemplate;
 32      }
 33
 34      @Override
 35      @CircuitBreaker(name = "groq")
 36      public String sendPrompt(String prompt) {
 37          HttpHeaders headers = new HttpHeaders();
 38          headers.setContentType(MediaType.APPLICATION_JSON);
 39          headers.setBearerAuth(apiKey);
 40
 41          Map<String, Object> body = Map.of(
 42                  "model", model,
 43                  "messages", List.of(Map.of("role", "user", "content", prompt))
 44          );
 45
 46          HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
 47
 48          ResponseEntity<OllamaChatResponse> response =
 49                  restTemplate.postForEntity(baseUrl, entity, OllamaChatResponse.class);
 50
 51          return response.getBody()
 52                  .getChoices()
 53                  .get(0)
 54                  .getMessage()
 55                  .getContent();
 56      }
 57
 58      @Override
 59      public String getProviderName() {
 60          return "groq";
 61      }
 62  }
```

Same shape with three differences: an API key (**21-22**), sent as `Authorization: Bearer` (**39**), and its own breaker (**35**). Groq uses the same format, so the response class is reused.

**Circuit breaker states** (window 5, threshold 50%, wait 15 s, 2 trial calls):

```
CLOSED --(at least 3 of the last 5 calls failed)--> OPEN
OPEN --(15 s pass, next call arrives)--> HALF_OPEN
HALF_OPEN --(trial calls succeed)--> CLOSED
HALF_OPEN --(50% or more fail)--> OPEN
```

While open, the method is not run: `CallNotPermittedException` is thrown at once, the loop catches it and goes to Groq. The point is to **stop waiting on something known to be broken**. Each gateway has its own breaker state.

### 4.8 Logging usage

**`G/service/impl/ChatServiceImpl.java`**
```java
 55      @Async
 56      protected void logUsageAsync(String clientId, String provider, String status) {
 57          try {
 58              costTrackingClient.logUsage(clientId, provider, status);
 59          } catch (Exception e) {
 60              System.err.println("Failed to log usage: " + e.getMessage());
 61          }
 62      }
 63  }
```

It calls the cost client and swallows errors, so a logging problem never breaks a chat.

⚠️ **`@Async` does nothing here.** Spring implements it with a **proxy**, a wrapper around the bean. `logUsageAsync(...)` on line 44 is really `this.logUsageAsync(...)`, which never passes through the wrapper. So it runs on the request thread and the user waits. The fix is to move `@Async` to a method in another bean.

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
 10  @RestControllerAdvice
 11  public class GlobalExceptionHandler {
 12      @ExceptionHandler(RateLimitExceededException.class)
 13      public ResponseEntity<Map<String, String>> handleRateLimit(RateLimitExceededException ex) {
 14          return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
 15                  .body(Map.of("error", "rate_limit_exceeded", "message", ex.getMessage()));
 16      }
 17
 18  }
```

- A custom unchecked exception.
- `@RestControllerAdvice` handles exceptions from any controller. This one becomes **429 Too Many Requests** with a JSON body.
- Only this exception is handled; everything else gets Spring's default error.
- The filter writes its own 401s because filters run before controllers, outside this handler's reach.

---

## 5. Usage tracking

### 5.1 The gateway sends it

**`G/client/CostTrackingClient.java`**
```java
  3  public interface CostTrackingClient {
  4      void logUsage(String clientId, String provider, String status);;
  5  }
```

**`G/client/impl/CostTrackingClientImpl.java`**
```java
 13  @Component
 14  public class CostTrackingClientImpl implements CostTrackingClient {
 15
 16      private final RestTemplate loadBalancedRestTemplate;
 17
 18      public CostTrackingClientImpl(@Qualifier("loadBalancedRestTemplate") RestTemplate loadBalancedRestTemplate) {
 19          this.loadBalancedRestTemplate = loadBalancedRestTemplate;
 20      }
 21
 22      @Override
 23      public void logUsage(String clientId, String provider, String status) {
 24          // building the json to send as Request Body
 25          HttpHeaders headers = new HttpHeaders();
 26          headers.setContentType(MediaType.APPLICATION_JSON);
 27
 28          Map<String, Object> body = Map.of(
 29                  "clientId", clientId,
 30                  "provider", provider,
 31                  "tokensEstimate", 0,
 32                  "status", status
 33          );
 34
 35          HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
 36
 37          loadBalancedRestTemplate.postForEntity(
 38                  "http://cost-tracking-service/internal/usage",
 39                  entity,
 40                  Void.class
 41          );
 42      }
 43  }
```

- **18** `@Qualifier` picks the load-balanced `RestTemplate`.
- **25-26** JSON headers.
- **28-33** The body. ⚠️ `tokensEstimate` is always `0`.
- **37-41** `cost-tracking-service` is not a DNS name you configured here: the load balancer asks Eureka for an instance and substitutes its address.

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
| No `Authorization` header | 401 `missing_api_key` | filter 45-50 |
| Wrong or disabled key | 401 `invalid_api_key` | filter 57-62 |
| Bucket empty | 429 | controller 33-34 |
| Ollama errors | Groq answers, client sees no error | service 46-49 |
| Ollama keeps failing | breaker opens, Groq used at once | 4.7 |
| Ollama hangs | ⚠️ request hangs, no timeout; Nginx gives up after 60 s by default | |
| Both providers fail | logged as `none`/`failed`, 500 | service 51-52 |
| Redis down | 500, requests are refused (fails closed) | |
| Postgres down | 500 at authentication | |
| Cost service down | chat succeeds, record lost | service 59-60 |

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
| `starter-test` | JUnit (tests only) |

The cost service has web, JPA, Postgres, config and Eureka. The Eureka and Config servers each have their server starter.

`mvnw` and `mvnw.cmd` are generated scripts that download the right Maven version. The test classes are empty `contextLoads` checks.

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
`demo.sh` creates a key, sends chats, triggers the limit and reads usage. ⚠️ It is wrapped in `cat > demo.sh << 'EOF'`, so running it only rewrites the file. The Postman collection holds the same requests.

---

## 8. Interview questions

**Why a gateway at all?** So each app does not repeat auth, limits, failover and usage tracking, and provider keys stay in one place.

**Why token bucket?** It allows short bursts while limiting the average. A fixed window lets a client send double at the boundary between two windows.

**Why Redis, not memory?** Three instances must share one count.

**What if two requests arrive at the same moment?** The Lua script runs atomically, so one reads the other's result.

**Why keys hashed with SHA-256?** See 3.5.

**Retry vs circuit breaker vs fallback?** Retry tries the same thing again. A breaker stops calling something that keeps failing. Fallback uses something else. This project has the last two, no retry.

**Why Eureka if Nginx lists the gateways by hand?** Only the gateway → cost service call uses discovery. In Kubernetes, built-in service discovery could replace Eureka.

**Why a separate cost service?** So it can fail or scale independently. To be honest about it: today both share one database, and the call is effectively synchronous.

**Is it stateless?** No server sessions; shared state is in Postgres and Redis. The exception is circuit breaker state, which is per instance.

**How would you scale to 10× traffic?** Add timeouts and connection pooling, cache key lookups, make logging truly async, enable virtual threads, add gateway instances, then look at Redis and Postgres.

**What would you improve?** (Have this ready.) "Timeouts on provider calls, authentication on the admin endpoint, using the per-key limit I already store, making usage logging really async, and adding integration tests."

**Tell me about a bug you found.** `@Async` self-invocation (4.8) is a strong answer. Reproduce and fix it first, so the story is yours.

**What should you not claim?** Non-blocking logging, per-client limits, token or cost tracking, or that load testing proved the limiter.

---

## 9. Cheat sheet

- **Ports:** Nginx 80 · gateway 8081 · cost 8082 · Eureka 8761 · Config 8888 · Redis 6379 · Postgres 5432
- **Flow:** Nginx → filter (hash, Postgres) → controller → Redis Lua → service → Ollama, else Groq → cost service → response
- **Limits:** capacity 5, refill about 1 per minute
- **Breaker:** 5-call window, 50%, 15 s open, 2 trial calls
- **Tables:** `api_keys`, `usage_log`
- **Endpoints:** `POST /admin/keys`, `POST /v1/chat`, `POST /internal/usage`, `GET /usage/{clientId}`
- **Status codes:** 200, 401, 429, 500
- **Patterns:** layered architecture, dependency injection, repository, DTO, strategy, filter chain, circuit breaker, service discovery, central configuration

**Practise:** close this file, draw the flow on paper, and explain each arrow aloud. Then explain the Lua script and the failover loop line by line, since those are the most likely deep questions.
