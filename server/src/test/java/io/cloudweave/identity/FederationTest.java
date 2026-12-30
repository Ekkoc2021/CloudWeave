package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

class FederationTest {
    private static final String CALLBACK = "https://console.example/";
    private static final String ISSUER = "https://id.example/tenant-west";
    private static final String CLIENT = "cloudweave";
    private static KeyPair keys;
    private static FederationSettings.Oidc config;

    @BeforeAll
    static void providerFixture() throws Exception {
        keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        String pem =
                "-----BEGIN PUBLIC KEY-----\n"
                        + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())
                        + "\n-----END PUBLIC KEY-----";
        config =
                new FederationSettings.Oidc(
                        true,
                        ISSUER,
                        ISSUER + "/authorize",
                        ISSUER + "/token",
                        CALLBACK,
                        CLIENT,
                        "fixture-secret",
                        pem);
    }

    @Test
    void disabledUnlessConfigured() {
        var service = new Federation(new FederationSettings(null, null), null, null);
        assertThat(service.ldapEnabled()).isFalse();
        assertThat(service.oidcEnabled()).isFalse();
        assertThatThrownBy(() -> service.begin("partial")).isInstanceOf(Fault.class);
        assertThatThrownBy(service::directory).isInstanceOf(Fault.class);
        assertThat(config.toString()).doesNotContain("fixture-secret");
    }

    @Test
    void rejectInsecureOrVariableEndpoints() {
        for (String url :
                List.of(
                        "http://id.example",
                        "https://a@id.example",
                        "https://id.example?scope=other",
                        "https://id.example#legacy")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> Federation.endpoint(url, "https"));
        }
    }

    @Test
    void proofIsBoundToThisBrowserAndNotIncludedInAuthorizationUrl() {
        var flows = mock(FederationFlows.class);
        var proof = org.mockito.ArgumentCaptor.forClass(FederationFlows.Proof.class);
        var oidc =
                new FederationOidc(
                        config,
                        flows,
                        (settings, form) -> {
                            assertThat(param(form, "code_verifier"))
                                    .isEqualTo(proof.getValue().verifier());
                            assertThat(param(form, "redirect_uri")).isEqualTo(CALLBACK);
                            assertThat(param(form, "code")).isEqualTo("code+x&test");
                            return sign(
                                    builder -> builder.claim("nonce", proof.getValue().nonce()));
                        });
        String browser = "x".repeat(43);
        String url = oidc.begin(browser);
        var query = URI.create(url).getRawQuery();
        var state = param(query, "state");
        verify(flows).issue(eq(state), eq(browser), proof.capture());
        assertThat(url).doesNotContain(proof.getValue().verifier(), browser, "fixture-secret");
        assertThat(param(query, "code_challenge"))
                .isEqualTo(Federation.digest(proof.getValue().verifier()));
        assertThat(param(query, "code_challenge_method")).isEqualTo("S256");
        assertThat(param(query, "nonce")).isEqualTo(proof.getValue().nonce());
        when(flows.consume(state, browser))
                .thenReturn(proof.getValue())
                .thenThrow(Federation.denied());
        var subject = oidc.callback("code+x&test", state, browser);
        assertThat(subject.provider()).isEqualTo("OIDC");
        assertThat(subject.subject()).startsWith("id.example:").doesNotContain("external-subject");
        assertThat(subject.subject())
                .isNotEqualTo(
                        Federation.subject(
                                URI.create("https://id.example/tenant-east"), "external-subject"));
        assertThatThrownBy(() -> oidc.callback("code+x&test", state, browser))
                .isInstanceOf(Fault.class);
    }

    @Test
    void malformedStateNeverReachesTokenExchange() {
        var flows = mock(FederationFlows.class);
        var exchange = mock(FederationOidc.Exchange.class);
        var oidc = new FederationOidc(config, flows, exchange);
        assertThatThrownBy(() -> oidc.begin("bad")).isInstanceOf(Fault.class);
        assertThatThrownBy(() -> oidc.callback("code", "bad", "x".repeat(43)))
                .isInstanceOf(Fault.class);
        verifyNoInteractions(flows, exchange);
    }

    @Test
    void claimsCannotCrossTenantClientNonceOrValidityBoundary() {
        var flows = mock(FederationFlows.class);
        when(flows.consume(anyString(), anyString()))
                .thenReturn(new FederationFlows.Proof("verifier", "nonce"));
        List<Consumer<JWTClaimsSet.Builder>> invalid =
                List.of(
                        b -> b.issuer("https://id.example/tenant-east"),
                        b -> b.audience("another-client"),
                        b -> b.audience(List.of(CLIENT, "other")),
                        b -> b.claim("azp", "other"),
                        b -> b.claim("nonce", "other"),
                        b -> b.subject(null),
                        b -> b.issueTime(null),
                        b -> b.expirationTime(null),
                        b -> b.expirationTime(Date.from(Instant.now().minusSeconds(5))),
                        b -> b.issueTime(Date.from(Instant.now().minusSeconds(600))));
        for (var change : invalid) {
            var oidc = new FederationOidc(config, flows, (settings, form) -> sign(change));
            assertThatThrownBy(() -> oidc.callback("code", "s".repeat(43), "b".repeat(43)))
                    .isInstanceOfSatisfying(Fault.class, f -> assertThat(f.status).isEqualTo(401));
        }
    }

    private static String param(String query, String key) {
        var value =
                Arrays.stream(query.split("&"))
                        .filter(s -> s.startsWith(key + "="))
                        .findFirst()
                        .orElseThrow()
                        .substring(key.length() + 1);
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String sign(Consumer<JWTClaimsSet.Builder> change) {
        var builder =
                new JWTClaimsSet.Builder()
                        .issuer(ISSUER)
                        .subject("external-subject")
                        .audience(CLIENT)
                        .claim("nonce", "nonce")
                        .issueTime(new Date())
                        .expirationTime(Date.from(Instant.now().plusSeconds(3600)));
        change.accept(builder);
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), builder.build());
        try {
            jwt.sign(new RSASSASigner(keys.getPrivate()));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new AssertionError(e);
        }
    }
}
