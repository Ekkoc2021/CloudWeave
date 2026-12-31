package io.cloudweave.identity;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;

import jakarta.servlet.DispatcherType;

import org.springframework.context.annotation.*;
import org.springframework.security.authorization.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

@Configuration
class Security {
    // A new endpoint is closed to approval-only accounts unless explicitly listed below.
    private static AuthorizationManager<RequestAuthorizationContext> standardWorkspace() {
        return AuthorizationManagers.allOf(
                AuthenticatedAuthorizationManager.authenticated(),
                AuthorizationManagers.not(
                        AuthorityAuthorizationManager.hasAuthority(Identities.REVIEW_ONLY)));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector remote;

    @Bean
    SecurityFilterChain http(HttpSecurity http, Identities access, ObjectMapper json)
            throws Exception {
        if (remote != null)
            http.addFilterBefore(
                    new IdentityAvailability(json),
                    org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter.class);
        return http.csrf(c -> c.disable())
                .sessionManagement(m -> m.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(
                        a ->
                                a.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR)
                                        .permitAll()
                                        .requestMatchers(
                                                "/",
                                                "/index.html",
                                                "/identity.js",
                                                "/identity.css",
                                                "/operations.css",
                                                "/operations.js",
                                                "/offboarding.js",
                                                "/app.css",
                                                "/app.js",
                                                "/workspace.css",
                                                "/workspace.js",
                                                "/guided.js",
                                                "/guided.css",
                                                "/onboarding.js",
                                                "/onboarding.css",
                                                "/quality.js",
                                                "/quality.css",
                                                "/quality-regression.js",
                                                "/quality-access.js",
                                                "/quality-api.js",
                                                "/quality-api.css",
                                                "/invoke.mjs",
                                                "/approvals.js",
                                                "/run-progress.js",
                                                "/studio.js",
                                                "/evaluation.js",
                                                "/evaluation-insights.js",
                                                "/evaluation-lab.js",
                                                "/studies.js",
                                                "/probes.js",
                                                "/evaluation-alerts.js",
                                                "/evaluation-blind.js",
                                                "/continuity.js",
                                                "/enterprise.js",
                                                "/centers.js",
                                                "/permissions.js",
                                                "/capabilities.js",
                                                "/retrieval.js",
                                                "/memory.js",
                                                "/governance.js",
                                                "/workflows.js",
                                                "/production.js",
                                                "/business.js",
                                                "/blind.js",
                                                "/actuator/health/readiness",
                                                "/actuator/health/liveness",
                                                "/apps/*",
                                                "/actuator/health")
                                        .permitAll()
                                        .requestMatchers(
                                                org.springframework.http.HttpMethod.GET,
                                                "/learn/status",
                                                "/learn/*.html")
                                        .permitAll()
                                        .requestMatchers(
                                                org.springframework.http.HttpMethod.GET,
                                                "/v1/me",
                                                "/v1/inbox",
                                                "/v1/inbox/messages",
                                                "/admin/tool-approvals")
                                        .authenticated()
                                        .requestMatchers(
                                                org.springframework.http.HttpMethod.POST,
                                                "/v1/console/logout",
                                                "/v1/inbox/handover",
                                                "/v1/inbox/messages/*/read",
                                                "/v1/inbox/messages/read-all",
                                                "/admin/tool-approvals/*/decisions")
                                        .authenticated()
                                        .anyRequest()
                                        .access(standardWorkspace()))
                .headers(
                        h ->
                                h.contentSecurityPolicy(
                                        p ->
                                                p.policyDirectives(
                                                        "default-src 'self'; object-src 'none';"
                                                            + " base-uri 'none'; frame-ancestors"
                                                            + " 'none'")))
                .oauth2ResourceServer(
                        o ->
                                o.opaqueToken(t -> t.introspector(remote == null ? access::authenticate : remote))
                                        .authenticationEntryPoint(
                                                (req, res, err) -> {
                                                    res.setStatus(401);
                                                    res.setHeader("WWW-Authenticate", "Bearer");
                                                    res.setContentType("application/json");
                                                    json.writeValue(
                                                            res.getOutputStream(),
                                                            new Fault(
                                                                            401,
                                                                            "UNAUTHENTICATED",
                                                                            "需要有效的访问令牌")
                                                                    .problem());
                                                }))
                .build();
    }
}
