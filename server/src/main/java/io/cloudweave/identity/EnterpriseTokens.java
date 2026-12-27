package io.cloudweave.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/**
 * Deployment pins the issuer and verification key. Token claims can identify a mapping, never grant
 * permissions.
 */
@Component
final class EnterpriseTokens {
    record Binding(String project, String clientId, String subject, Instant expiry) {}

    private final JwtDecoder decoder;
    private final String audience;

    EnterpriseTokens(
            @Value("${cw.enterprise.issuer:}") String issuer,
            @Value("${cw.enterprise.audience:}") String audience,
            @Value("${cw.enterprise.public-key:}") String pem) {
        this.audience = audience;
        if (issuer.isBlank() && audience.isBlank() && pem.isBlank()) {
            decoder = null;
            return;
        }
        if (issuer.isBlank() || audience.isBlank() || pem.isBlank())
            throw new IllegalArgumentException("Incomplete enterprise verifier");
        var key =
                RsaKeyConverters.x509()
                        .convert(
                                new ByteArrayInputStream(
                                        pem.replace("\\n", "\n")
                                                .getBytes(StandardCharsets.US_ASCII)));
        var verifier = NimbusJwtDecoder.withPublicKey(Objects.requireNonNull(key)).build();
        verifier.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
        decoder = verifier;
    }

    Optional<Binding> verify(String token) {
        if (decoder == null || token.length() > 16384 || !token.contains("."))
            return Optional.empty();
        try {
            var jwt = decoder.decode(token);
            var expiry = jwt.getExpiresAt();
            if (jwt.getAudience() == null
                    || !jwt.getAudience().contains(audience)
                    || expiry == null
                    || !expiry.isAfter(Instant.now())) return Optional.empty();
            var claims = jwt.getClaims();
            if (claims.get("project") instanceof String project
                    && claims.get("client_id") instanceof String client
                    && claims.get("sub") instanceof String subject)
                return Optional.of(new Binding(project, client, subject, expiry));
        } catch (JwtException | IllegalArgumentException ignored) {
            /* No token or claim data in diagnostics. */
        }
        return Optional.empty();
    }
}
