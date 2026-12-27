package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.*;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.MemberProfile.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.security.*;
import java.time.Instant;
import java.util.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.clients[0].project=testa",
            "cw.clients[0].client=test",
            "cw.clients[0].user=owner",
            "cw.clients[0].token=integration-test-only-access-000001",
            "cw.clients[0].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
@AutoConfigureMockMvc
class MemberDirectoryTest {
    @Autowired MockMvc mvc;
    private static KeyPair pair;

    @DynamicPropertySource
    static void verifier(DynamicPropertyRegistry registry) throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        pair = generator.generateKeyPair();
        registry.add("cw.enterprise.issuer", () -> "https://login.example.test");
        registry.add("cw.enterprise.audience", () -> "cw");
        registry.add(
                "cw.enterprise.public-key",
                () ->
                        "-----BEGIN PUBLIC KEY-----\n"
                                + Base64.getMimeEncoder()
                                        .encodeToString(pair.getPublic().getEncoded())
                                + "\n-----END PUBLIC KEY-----");
    }

    @Test
    void signedAccessTokenCannotChooseLocalRoleAndLosesAccessOnDisable() throws Exception {
        var profile =
                new MemberProfile(
                        Role.VIEWER, Channel.ENTERPRISE, true, false, 2, "web", "employee", empty);
        var claims =
                new JWTClaimsSet.Builder()
                        .issuer("https://login.example.test")
                        .audience("cw")
                        .subject("employee")
                        .claim("project", "testa")
                        .claim("client_id", "web")
                        .claim("role", "OWNER")
                        .expirationTime(Date.from(Instant.now().plusSeconds(90)))
                        .build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner(pair.getPrivate()));
        var header = "Bearer " + jwt.serialize();
        mvc.perform(get("/v1/me").header("Authorization", header))
                .andExpect(status().isUnauthorized());
        members.save(owner, "staff", 0, profile);
        mvc.perform(get("/v1/me").header("Authorization", header))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("VIEWER"))
                .andExpect(jsonPath("$.user").value("staff"));
        mvc.perform(get("/admin/access/members").header("Authorization", header))
                .andExpect(status().isForbidden());
        members.revoke(owner, "staff", 1);
        mvc.perform(get("/v1/me").header("Authorization", header))
                .andExpect(status().isUnauthorized());
    }

    @Autowired Memberships members;
    @Autowired MemberDirectory directory;
    @Autowired Identities identities;

    @Autowired JdbcTemplate db;
    final Actor owner = new Actor("testa", "test", "owner", true, Set.of(), Set.of());
    final Rights empty = new Rights(Set.of(), Set.of(), Set.of());

    @Test
    void mappedProjectClientAndSubjectAreAllRequired() {
        var profile =
                new MemberProfile(
                        Role.VIEWER, Channel.ENTERPRISE, true, false, 2, "portal", "sub", empty);
        members.save(owner, "testuser", 0, profile);
        var until = Instant.now().plusSeconds(90);
        var actor =
                directory
                        .enterprise(new EnterpriseTokens.Binding("testa", "portal", "sub", until))
                        .orElseThrow();
        assertThat(actor.admin()).isFalse();
        identities.fresh(actor);
        for (var mismatch :
                List.of(
                        new EnterpriseTokens.Binding("testb", "portal", "sub", until),
                        new EnterpriseTokens.Binding("testa", "other", "sub", until),
                        new EnterpriseTokens.Binding("testa", "portal", "else", until)))
            assertThat(directory.enterprise(mismatch)).isEmpty();
        assertThatThrownBy(
                        () ->
                                identities.resolve(
                                        actor.project(),
                                        actor.client(),
                                        actor.user(),
                                        Instant.EPOCH))
                .isInstanceOf(Fault.class);
        members.revoke(owner, "testuser", 1);
        assertThatThrownBy(() -> identities.fresh(actor)).isInstanceOf(Fault.class);
    }

    @Test
    void expiredKeysAndReactivatedMembershipsCannotResumeQueuedWork() {
        var profile = new MemberProfile(Role.VIEWER, Channel.KEY, true, true, 2, null, null, empty);
        members.save(owner, "testkey", 0, profile);
        var raw = members.rotate(owner, "testkey", 1, 1).token();
        var actor = directory.token(raw).orElseThrow();
        assertThat(
                        db.queryForObject(
                                "select secret_hash from cw_member where project='testa' and"
                                        + " member='testkey'",
                                String.class))
                .isEqualTo(Credential.digest(raw));
        db.update(
                "update cw_member set valid_until=clock_timestamp()-interval '1 second' where"
                        + " project='testa' and member='testkey'");
        assertThat(directory.token(raw)).isEmpty();
        assertThatThrownBy(() -> identities.fresh(actor)).isInstanceOf(Fault.class);
        members.revoke(owner, "testkey", 2);
        members.save(owner, "testkey", 3, profile);
        members.rotate(owner, "testkey", 4, 1);
        assertThatThrownBy(
                        () ->
                                identities.resolve(
                                        actor.project(),
                                        actor.client(),
                                        actor.user(),
                                        actor.validUntil()))
                .isInstanceOf(Fault.class);
    }
}
