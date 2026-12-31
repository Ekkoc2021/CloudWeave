package io.cloudweave.identity;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class LoginSecurity {
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "cw.domain", havingValue = "iam", matchIfMissing = true)
    ApplicationRunner workspaceBootstrap(
            WorkspaceDirectory workspaces,
            Access access,
            LoginAccounts accounts,
            LoginPolicy policy) {
        return ignored -> {
            policy.verifyIsolation(access);
            if (access.projects().isEmpty() && !accounts.installed() && !policy.configured())
                throw new IllegalStateException(
                        "Provide CW_SETUP_TOKEN before first use or configure service credentials");
            workspaces.initialize(access.projects());
        };
    }

    // A platform login cannot authenticate /v1 or /admin; those routes only see project Actors.
    @Bean
    @Order(1)
    SecurityFilterChain console(HttpSecurity http, LoginSessions sessions, ObjectMapper json)
            throws Exception {
        return http.securityMatcher("/identity/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(
                        a ->
                                a.requestMatchers(HttpMethod.GET, "/identity/status")
                                        .permitAll()
                                        .requestMatchers(
                                                HttpMethod.POST,
                                                "/identity/setup",
                                                "/identity/login",
                                                "/identity/ldap",
                                                "/identity/oidc/start",
                                                "/identity/oidc/callback")
                                        .permitAll()
                                        .requestMatchers("/identity/admin/**")
                                        .hasAuthority("SUPER_ADMIN")
                                        .requestMatchers(
                                                "/identity/logout",
                                                "/identity/password",
                                                "/identity/mfa/**")
                                        .authenticated()
                                        .anyRequest()
                                        .hasAuthority("CONSOLE"))
                .oauth2ResourceServer(
                        o ->
                                o.opaqueToken(t -> t.introspector(sessions::authenticate))
                                        .authenticationEntryPoint(
                                                (req, res, e) -> {
                                                    res.setStatus(401);
                                                    res.setContentType("application/json");
                                                    json.writeValue(
                                                            res.getOutputStream(),
                                                            new Fault(
                                                                            401,
                                                                            "SESSION_EXPIRED",
                                                                            "登录已失效，请重新登录")
                                                                    .problem());
                                                })
                                        .accessDeniedHandler(
                                                (req, res, e) -> {
                                                    res.setStatus(403);
                                                    res.setContentType("application/json");
                                                    json.writeValue(
                                                            res.getOutputStream(),
                                                            Fault.forbidden().problem());
                                                }))
                .build();
    }
}
