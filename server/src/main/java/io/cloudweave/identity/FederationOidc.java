package io.cloudweave.identity;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import javax.net.ssl.HttpsURLConnection;

/** Authorization Code + S256 for a confidential client with pinned issuer and RS256 key. */
final class FederationOidc {
    @FunctionalInterface
    interface Exchange {
        String idToken(FederationSettings.Oidc config, String form);
    }

    private final FederationSettings.Oidc config;
    private final FederationFlows flows;
    private final URI issuer;
    private final JwtDecoder verifier;
    private final Exchange exchange;
    private static final SecureRandom RANDOM = new SecureRandom();

    FederationOidc(FederationSettings.Oidc config, JdbcTemplate db, PlatformTransactionManager tx) {
        this(config, new FederationFlows(db, tx), FederationOidc::exchange);
    }

    FederationOidc(FederationSettings.Oidc config, FederationFlows flows, Exchange exchange) {
        this.config = config;
        this.flows = flows;
        this.exchange = exchange;
        issuer = Federation.endpoint(config.issuer(), "https");
        Federation.endpoint(config.authorizationUri(), "https");
        Federation.endpoint(config.tokenUri(), "https");
        URI callback = Federation.endpoint(config.redirectUri(), "https");
        if (!"/".equals(callback.getRawPath())
                || blank(config.clientId())
                || blank(config.clientSecret())
                || blank(config.publicKey()))
            throw new IllegalArgumentException(
                    "OIDC requires / callback, client credentials and public key");
        var key =
                RsaKeyConverters.x509()
                        .convert(
                                new ByteArrayInputStream(
                                        config.publicKey()
                                                .replace("\\n", "\n")
                                                .getBytes(StandardCharsets.US_ASCII)));
        if (key == null || key.getModulus().bitLength() < 2048)
            throw new IllegalArgumentException("Invalid OIDC RSA key");
        var decoder =
                NimbusJwtDecoder.withPublicKey(key)
                        .signatureAlgorithm(SignatureAlgorithm.RS256)
                        .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(config.issuer()));
        verifier = decoder;
    }

    String begin(String binding) {
        if (!challenge(binding)) throw Federation.denied();
        var proof = new FederationFlows.Proof(random(), random());
        var state = random();
        flows.issue(state, binding, proof);
        return config.authorizationUri()
                + "?"
                + form(
                        Map.of(
                                "response_type",
                                "code",
                                "scope",
                                "openid",
                                "client_id",
                                config.clientId(),
                                "redirect_uri",
                                config.redirectUri(),
                                "state",
                                state,
                                "nonce",
                                proof.nonce(),
                                "code_challenge_method",
                                "S256",
                                "code_challenge",
                                Federation.digest(proof.verifier())));
    }

    Federation.Subject callback(String code, String state, String binding) {
        if (blank(code) || code.length() > 4096 || !challenge(state) || !challenge(binding))
            throw Federation.denied();
        // Consume before contacting the token endpoint. No automatic retry on network failure.
        var proof = flows.consume(state, binding);
        var token =
                exchange.idToken(
                        config,
                        form(
                                Map.of(
                                        "grant_type",
                                        "authorization_code",
                                        "redirect_uri",
                                        config.redirectUri(),
                                        "code",
                                        code,
                                        "code_verifier",
                                        proof.verifier())));
        return verifiedSubject(token, proof.nonce());
    }

    private Federation.Subject verifiedSubject(String token, String nonce) {
        if (blank(token) || token.length() > 16384) throw Federation.denied();
        try {
            var jwt = verifier.decode(token);
            var now = Instant.now();
            var expires = jwt.getExpiresAt();
            var issued = jwt.getIssuedAt();
            var audience = jwt.getAudience();
            var party = jwt.getClaims().get("azp");
            var sub = jwt.getSubject();
            if (expires == null
                    || !expires.isAfter(now)
                    || issued == null
                    || issued.isAfter(now.plusSeconds(30))
                    || issued.isBefore(now.minusSeconds(330))
                    || !issued.isBefore(expires)
                    || audience == null
                    || !audience.contains(config.clientId())
                    || ((audience.size() > 1 || party != null) && !config.clientId().equals(party))
                    || !nonce.equals(jwt.getClaims().get("nonce"))
                    || blank(sub)
                    || sub.length() > 255
                    || sub.chars().anyMatch(Character::isISOControl)) throw Federation.denied();
            return new Federation.Subject("OIDC", Federation.subject(issuer, sub));
        } catch (JwtException | IllegalArgumentException | ClassCastException invalid) {
            throw Federation.denied();
        }
    }

    private static String exchange(FederationSettings.Oidc config, String form) {
        HttpsURLConnection conn = null;
        try {
            conn = (HttpsURLConnection) URI.create(config.tokenUri()).toURL().openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(6000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            String client = encode(config.clientId()) + ":" + encode(config.clientSecret());
            conn.setRequestProperty(
                    "Authorization",
                    "Basic "
                            + Base64.getEncoder()
                                    .encodeToString(client.getBytes(StandardCharsets.US_ASCII)));
            byte[] request = form.getBytes(StandardCharsets.US_ASCII);
            conn.setFixedLengthStreamingMode(request.length);
            try (var out = conn.getOutputStream()) {
                out.write(request);
            }
            int status = conn.getResponseCode();
            if (status != 200) {
                if (status == 400 || status == 401) throw Federation.denied();
                throw Federation.offline();
            }
            try (var in = conn.getInputStream()) {
                byte[] bytes = in.readNBytes(65537);
                if (bytes.length > 65536) throw Federation.offline();
                var json = new ObjectMapper().readTree(bytes);
                if (json == null || json.has("error")) throw Federation.denied();
                return json.path("id_token").textValue();
            }
        } catch (IOException e) {
            throw Federation.offline();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static boolean challenge(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{43}");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String random() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> e.getKey() + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
