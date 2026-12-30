package io.cloudweave.identity;

import static org.assertj.core.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@SpringBootTest(
        properties = {
            "cw.worker-enabled=false",
            "cw.model.chat-key=integration-test-only",
            "cw.clients[0].project=window",
            "cw.clients[0].client=test",
            "cw.clients[0].user=user",
            "cw.clients[0].token=test-placeholder-for-window-lab-00001",
            "cw.clients[0].admin=true"
        })
@EnabledIfEnvironmentVariable(named = "CW_DB_TEST", matches = "true")
@Transactional
class FederationBindingsTest {
    @Autowired LoginAccounts accounts;
    @Autowired LoginManager login;
    @Autowired JdbcTemplate db;
    private final String username = "user-" + UUID.randomUUID();
    private final String subject = "directory.example:" + Federation.digest(username);

    @Test
    void importThenMovePreservesIdentityWithoutGrantingProjectOrTakingOverNames() {
        var user = new Federation.Entry(username, "林伟", "政企/专线", subject);
        var result = accounts.sync(List.of(user));
        assertThat(result.created()).isEqualTo(1);
        var first = accounts.get(username);
        assertThat(first.superAdmin()).isFalse();
        assertThat(first.department()).isNotNull();
        assertThat(accounts.sync(List.of(user)).updated()).isZero();

        var other = new Federation.Entry(username, "另一人", "市场", subject + "-different");
        assertThat(accounts.sync(List.of(other)).skipped()).isEqualTo(1);
        assertThat(accounts.get(username).ldapSubject()).isEqualTo(subject);

        var moved = new Federation.Entry("moved-user", "林伟 · 调岗", "维护/值班", subject);
        assertThat(accounts.sync(List.of(moved)).updated()).isEqualTo(1);
        var updated = accounts.get(username);
        assertThat(updated.displayName()).isEqualTo(moved.displayName());
        assertThat(updated.department()).isNotEqualTo(first.department());
        var resultLogin =
                (LoginSessions.Login)
                        login.federated(new Federation.Subject("LDAP", subject), null);
        assertThat(resultLogin.username()).isEqualTo(username);
        assertThat(resultLogin.superAdmin()).isFalse();
        assertThat(count("cw_space_grant")).isZero();
    }

    @Test
    void externallyVerifiedSubjectRequiresExplicitMappingAndDisableRevokesLogin() {
        var oidc = new Federation.Subject("OIDC", subject);
        assertThat(login.federated(oidc, null)).isInstanceOf(LoginManager.Unbound.class);
        accounts.save(
                "root",
                new LoginAccounts.Update(
                        username, "林伟", null, false, true, 0, null, subject, null));
        assertThat(login.federated(new Federation.Subject("LDAP", subject), null))
                .isInstanceOf(LoginManager.Unbound.class);
        assertThat(count("cw_login_session")).isZero();
        assertThat(login.federated(oidc, null)).isInstanceOf(LoginSessions.Login.class);
        assertThat(count("cw_login_session")).isEqualTo(1);
        accounts.save(
                "root",
                new LoginAccounts.Update(
                        username, "林伟", null, false, false, 1, null, subject, null));
        assertThat(count("cw_login_session")).isZero();
        assertThatThrownBy(() -> login.federated(oidc, null)).isInstanceOf(Fault.class);
    }

    @Test
    void externalAccountCannotReceiveLocalPasswordOrSuperAdministrator() {
        for (var invalid :
                List.of(
                        new LoginAccounts.Update(
                                username, "林伟", null, true, true, 0, null, subject, null),
                        new LoginAccounts.Update(
                                username, "林伟", null, false, true, 0, "fixture", null, subject))) {
            assertThatThrownBy(() -> accounts.save("root", invalid)).isInstanceOf(Fault.class);
        }
    }

    private int count(String table) {
        return db.queryForObject(
                "select count(*) from " + table + " where username=?", Integer.class, username);
    }
}
