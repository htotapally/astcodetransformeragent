package com.aiops.governance.transformer.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.stream.Collectors;

@Configuration
@EnableWebSecurity
public class AgentSecurityConfig {

    @Bean
    public SecurityFilterChain agentSecurityFilterChain(HttpSecurity http, JwtDecoder jwtDecoder) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                .requestMatchers(HttpMethod.GET, "/.well-known/**").permitAll()
                .requestMatchers("/a2a/**", "/mcp/**", "/api/**").hasAnyRole("aiops-operator", "aiops-admin")
                .anyRequest().authenticated()
            )
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(jwt -> jwt
                    .decoder(jwtDecoder)
                    .jwtAuthenticationConverter(keycloakJwtAuthenticationConverter())
                )
            );
        return http.build();
    }

    @Bean
    public JwtDecoder jwtDecoder(
            @Value("${KEYCLOAK_JWKS_URI:http://aiops-keycloak:8080/realms/aiops/protocol/openid-connect/certs}") String jwkSetUri) {
        return NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
    }

    @Bean
    public JwtAuthenticationConverter keycloakJwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            Map<String, Object> realmAccess = jwt.getClaim("realm_access");
            if (realmAccess == null || !(realmAccess.get("roles") instanceof Collection<?> roles)) {
                return Collections.emptyList();
            }
            return roles.stream()
                .map(Object::toString)
                .map(role -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + role))
                .collect(Collectors.toList());
        });
        return converter;
    }
    @Bean
    public org.springframework.security.oauth2.client.registration.ClientRegistrationRepository clientRegistrationRepository(
            @Value("${KEYCLOAK_TOKEN_URI:http://aiops-keycloak:8080/realms/aiops/protocol/openid-connect/token}") String tokenUri,
            @Value("${KEYCLOAK_CLIENT_ID:ast-code-transformer-agent}") String clientId,
            @Value("${KEYCLOAK_CLIENT_SECRET:transformer-secret-change-me}") String clientSecret) {
        var registration = org.springframework.security.oauth2.client.registration.ClientRegistration
            .withRegistrationId("keycloak-m2m")
            .tokenUri(tokenUri)
            .clientId(clientId)
            .clientSecret(clientSecret)
            .authorizationGrantType(org.springframework.security.oauth2.core.AuthorizationGrantType.CLIENT_CREDENTIALS)
            .build();
        return new org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository(registration);
    }

    @Bean
    public org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager authorizedClientManager(
            org.springframework.security.oauth2.client.registration.ClientRegistrationRepository repo) {
        var service = new org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService(repo);
        var provider = org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder.builder()
            .clientCredentials()
            .build();
        var manager = new org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager(repo, service);
        manager.setAuthorizedClientProvider(provider);
        return manager;
    }

    @Bean
    public org.springframework.boot.web.client.RestClientCustomizer keycloakM2mRestClientCustomizer(
            org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager authorizedClientManager) {
        return builder -> builder.requestInterceptor((request, body, execution) -> {
            // Only attach Keycloak JWT to internal agent/MCP calls, not Bifrost LLM endpoints
            String host = request.getURI().getHost();
            String path = request.getURI().getPath(); if ((host != null && (host.contains("build-verifier") || host.contains("incident-triage") || host.contains("governance-coordinator"))) || (path != null && path.startsWith("/mcp/"))) {
                var authReq = org.springframework.security.oauth2.client.OAuth2AuthorizeRequest
                    .withClientRegistrationId("keycloak-m2m")
                    .principal("ast-code-transformer-agent")
                    .build();
                var client = authorizedClientManager.authorize(authReq);
                if (client != null && client.getAccessToken() != null) {
                    request.getHeaders().setBearerAuth(client.getAccessToken().getTokenValue());
                }
            }
            return execution.execute(request, body);
        });
    }

}