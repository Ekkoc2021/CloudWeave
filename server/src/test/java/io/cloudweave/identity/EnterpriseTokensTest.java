package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.*;

import org.junit.jupiter.api.*;

import java.security.*;
import java.time.Instant;
import java.util.*;

class EnterpriseTokensTest {
    private static final String ISSUER = "https://identity.example.test";
    private static final String AUDIENCE = "cloudweave";
    private static KeyPair pair;
    private static EnterpriseTokens verifier;

    @BeforeAll
    static void setup() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        pair = generator.generateKeyPair();
        var pem =
                "-----BEGIN PUBLIC KEY-----\n"
                        + Base64.getMimeEncoder().encodeToString(pair.getPublic().getEncoded())
                        + "\n-----END PUBLIC KEY-----";
        verifier = new EnterpriseTokens(ISSUER, AUDIENCE, pem);
    }

    private JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("user")
                .claim("project", "alpha")
                .claim("client_id", "portal")
                .claim("role", "OWNER")
                .expirationTime(Date.from(Instant.now().plusSeconds(120)));
    }

    private String signed(JWTClaimsSet.Builder c) throws Exception {
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), c.build());
        jwt.sign(new RSASSASigner(pair.getPrivate()));
        return jwt.serialize();
    }

    @Test
    void onlyExactSignedBindings() throws Exception {
        var actor = verifier.verify(signed(claims())).orElseThrow();
        assertThat(actor.project()).isEqualTo("alpha");
        assertThat(actor.subject()).isEqualTo("user");
        assertThat(actor.clientId()).isEqualTo("portal");
        assertThat(new EnterpriseTokens("", "", "").verify(signed(claims()))).isEmpty();
        assertThatThrownBy(() -> new EnterpriseTokens(ISSUER, "", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsWrongOrMissingClaimsAndInvalidSignature() throws Exception {
        for (var c :
                List.of(
                        claims().issuer("https://other.example.test"),
                        claims().audience("other"),
                        claims().subject(null),
                        claims().claim("client_id", null),
                        claims().claim("project", null),
                        claims().expirationTime(null),
                        claims().expirationTime(new Date(0))))
            assertThat(verifier.verify(signed(c))).isEmpty();
        var token = signed(claims());
        assertThat(verifier.verify(token.substring(0, token.lastIndexOf('.') + 1) + "AAAA"))
                .isEmpty();
    }
}
