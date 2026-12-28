package com.ai.gateway_service.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

/**
 * Every outgoing HTTP call has a timeout. Without one, a hung server holds the request forever
 * and the failover to the next provider never starts.
 */
@Configuration
public class RestTemplateConfig {

    /** Used to call the LLM providers. */
    @Bean
    public RestTemplate restTemplate(
            @Value("${llm.http.connect-timeout:2s}") Duration connectTimeout,
            @Value("${llm.http.read-timeout:25s}") Duration readTimeout) {
        return withTimeouts(connectTimeout, readTimeout);
    }

    /** Used to call our own services through Eureka. Much shorter: they should answer quickly. */
    @Bean
    @LoadBalanced
    public RestTemplate loadBalancedRestTemplate(
            @Value("${internal.http.connect-timeout:2s}") Duration connectTimeout,
            @Value("${internal.http.read-timeout:3s}") Duration readTimeout) {
        return withTimeouts(connectTimeout, readTimeout);
    }

    private static RestTemplate withTimeouts(Duration connectTimeout, Duration readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        return new RestTemplate(factory);
    }
}
