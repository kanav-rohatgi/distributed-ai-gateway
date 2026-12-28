package com.ai.gateway_service.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Grants the ADMIN role to requests that carry the admin secret.
 * It only authenticates; the admin filter chain in {@link SecurityConfig} does the rejecting.
 * If no secret is configured, nobody is an admin.
 */
public class AdminSecretFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Admin-Secret";

    private static final Logger log = LoggerFactory.getLogger(AdminSecretFilter.class);

    private final byte[] adminSecret;

    public AdminSecretFilter(String adminSecret) {
        if (adminSecret == null || adminSecret.isBlank()) {
            log.warn("ADMIN_SECRET is not set: every /admin request will be rejected");
            this.adminSecret = null;
        } else {
            this.adminSecret = adminSecret.getBytes(StandardCharsets.UTF_8);
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String supplied = request.getHeader(HEADER);
        // MessageDigest.isEqual does not stop at the first wrong byte, so timing does not reveal the secret
        if (adminSecret != null && supplied != null
                && MessageDigest.isEqual(adminSecret, supplied.getBytes(StandardCharsets.UTF_8))) {
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    "admin", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        }
        filterChain.doFilter(request, response);
    }
}
