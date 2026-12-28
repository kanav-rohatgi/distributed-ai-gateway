package com.ai.gateway_service.security;

import com.ai.gateway_service.controller.AdminController;
import com.ai.gateway_service.exception.GlobalExceptionHandler;
import com.ai.gateway_service.model.ApiKey;
import com.ai.gateway_service.repository.ApiKeyRepository;
import com.ai.gateway_service.util.ApiKeyHasher;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.net.URI;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs the real security chains and AdminController; only the database is mocked. */
class AdminAuthTest {

    private static final String SECRET = "test-admin-secret";
    private static final String CLIENT_KEY = "sk-valid-client-key";

    // @TestConfiguration, so that component scanning in the full-context tests skips it
    @TestConfiguration
    @EnableWebMvc
    @Import({SecurityConfig.class, AdminController.class, ApiKeyHasher.class, GlobalExceptionHandler.class})
    static class TestConfig {
        @Bean
        ApiKeyRepository apiKeyRepository() {
            return mock(ApiKeyRepository.class);
        }
    }

    @TestPropertySource(properties = "ratelimit.capacity=5")
    abstract static class Base {
        @Autowired
        WebApplicationContext context;
        @Autowired
        ApiKeyRepository repository;
        @Autowired
        ApiKeyHasher hasher;

        MockMvc mvc;

        @BeforeEach
        void setUp() {
            reset(repository);
            // One valid client key exists, to show it gives no admin rights
            when(repository.findByHashedKeyAndActiveTrue(hasher.hash(CLIENT_KEY)))
                    .thenReturn(Optional.of(new ApiKey("client", hasher.hash(CLIENT_KEY), 5.0)));
            mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", Filter.class))
                    .build();
        }

        MockHttpServletRequestBuilder createKey() {
            return post("/admin/keys").contentType(MediaType.APPLICATION_JSON).content("{\"clientName\":\"demo\"}");
        }

        void assertRejected(MockHttpServletRequestBuilder request) throws Exception {
            mvc.perform(request)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("invalid_admin_secret"));
            verify(repository, never()).save(any());
        }
    }

    @Nested
    @SpringJUnitWebConfig(TestConfig.class)
    @TestPropertySource(properties = "admin.secret=" + SECRET)
    class WithSecretConfigured extends Base {

        @Test
        void rejectsRequestWithoutSecret() throws Exception {
            assertRejected(createKey());
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "wrong", "test-admin-secre", SECRET + "x"})
        void rejectsWrongSecret(String supplied) throws Exception {
            assertRejected(createKey().header(AdminSecretFilter.HEADER, supplied));
        }

        @Test
        void rejectsClientApiKey() throws Exception {
            assertRejected(createKey().header("Authorization", "Bearer " + CLIENT_KEY));
        }

        @Test
        void rejectsEncodedPathWithClientApiKey() throws Exception {
            assertRejected(post(URI.create("/%61dmin/keys"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"clientName\":\"demo\"}")
                    .header("Authorization", "Bearer " + CLIENT_KEY));
        }

        @Test
        void createsKeyWithSecretAndNoClientKey() throws Exception {
            mvc.perform(createKey().header(AdminSecretFilter.HEADER, SECRET))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.apiKey").isNotEmpty());
            verify(repository).save(any(ApiKey.class));
        }

        @Test
        void validApiKeyPassesClientAuthentication() throws Exception {
            // 404, not 401: the key was accepted, and this test context has no ChatController
            mvc.perform(post("/v1/chat").header("Authorization", "Bearer " + CLIENT_KEY))
                    .andExpect(status().isNotFound());
        }

        @Test
        void unreachableDatabaseDuringKeyLookupIs503() throws Exception {
            when(repository.findByHashedKeyAndActiveTrue(any()))
                    .thenThrow(new DataAccessResourceFailureException("no connection"));
            mvc.perform(post("/v1/chat").header("Authorization", "Bearer " + CLIENT_KEY))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "15"))
                    .andExpect(jsonPath("$.error").value("service_unavailable"));
        }

        @Test
        void clientEndpointsStillNeedAnApiKey() throws Exception {
            mvc.perform(post("/v1/chat").header(AdminSecretFilter.HEADER, SECRET))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("missing_api_key"));
        }
    }

    @Nested
    @SpringJUnitWebConfig(TestConfig.class)
    @TestPropertySource(properties = "admin.secret=")
    class WithoutSecretConfigured extends Base {

        @Test
        void rejectsRequestWithoutSecret() throws Exception {
            assertRejected(createKey());
        }

        @Test
        void rejectsEmptySecretHeader() throws Exception {
            assertRejected(createKey().header(AdminSecretFilter.HEADER, ""));
        }
    }
}
