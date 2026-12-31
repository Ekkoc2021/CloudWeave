package io.cloudweave.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/** Dedicated provisioning credential. It cannot enter a console or authenticate a project call. */
@Configuration(proxyBeanMethods = false)
class ScimSecurity {
    static final String ROOT = "/identity/scim/v2";
    private final byte[] key;
    final URI issuer;

    ScimSecurity(
            @Value("${CW_SCIM_TOKEN:}") String token,
            @Value("${CW_SCIM_ISSUER:}") String domain,
            @Value("${CW_SETUP_TOKEN:}") String setup,
            @Value("${CW_MFA_KEY:}") String factor,
            Access access,
            FederationSettings settings) {
        if (token.isEmpty() && domain.isEmpty()) {
            issuer = null;
            key = null;
            return;
        }
        if (!token.matches("[A-Za-z0-9._~-]{32,192}")
                || token.startsWith("cw8_")
                || token.equals(setup)
                || token.equals(factor)
                || access.matchesCredential(token))
            throw new IllegalArgumentException(
                    "Provisioning requires an independent CW_SCIM_TOKEN");
        var oidc = settings.oidc();
        if (domain.length() > 512
                || (oidc != null && oidc.enabled() && !domain.equals(oidc.issuer())))
            throw new IllegalArgumentException("CW_SCIM_ISSUER must match the active OIDC issuer");
        issuer = Federation.endpoint(domain, "https");
        key = token.getBytes(StandardCharsets.UTF_8);
    }

    OAuth2AuthenticatedPrincipal authenticate(String supplied) {
        if (key == null || !MessageDigest.isEqual(key, supplied.getBytes(StandardCharsets.UTF_8)))
            throw new BadOpaqueTokenException("Invalid directory credential");
        return new DefaultOAuth2AuthenticatedPrincipal(
                "directory",
                Map.of("directory", true),
                List.of(new SimpleGrantedAuthority("SCIM")));
    }

    @Bean
    @Order(0)
    SecurityFilterChain provision(HttpSecurity http) throws Exception {
        return http.securityMatcher(ROOT + "/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().hasAuthority("SCIM"))
                .oauth2ResourceServer(o -> o.opaqueToken(t -> t.introspector(this::authenticate)))
                .build();
    }
}
