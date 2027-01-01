package io.cloudweave.transport;

import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IsolatedOnlineTest {
    @Test
    void failClosedOnAnUnassignedPoolOrStalePrimary() {
        var primary = mock(JdbcTemplate.class);
        when(primary.queryForObject("select current_database()", String.class)).thenReturn("cw_schema_wrong");
        assertThatThrownBy(() -> new OnlineData(primary, "runtime", true, true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OnlineData(primary, "tool", true, true))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OnlineData(primary, "knowledge", false, true))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_STORE118_JDBC", matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/cw_schema_[a-z0-9_]+")
    void allSevenPrimariesAndThreeHotClientsHaveDistinctScopes() throws Exception {
        var url = System.getenv("CW_STORE118_JDBC");
        var base = url.substring(url.lastIndexOf('/') + 1);
        for (String domain : List.of("iam","studio","runtime","model","tool","knowledge","evaluation")) {
            String suffix = domain.equals("runtime") ? "_online" : "";
            String login = base + suffix + "_" + domain;
            var password = System.getenv("CW_" + domain.toUpperCase(java.util.Locale.ROOT) + "_DB_PASSWORD");
            var db = new JdbcTemplate(new DriverManagerDataSource(url + suffix, login, password));
            for (String method : List.of("matches","isolated")) {
                var query = DomainLogin.class.getDeclaredMethod(method, String.class).getAnnotation(Select.class);
                String sql = String.join(" ", query.value()).replace("#{domain}", "'" + domain + "'");
                assertThat(db.queryForObject(sql, Boolean.class)).as("%s.%s", domain,method).isTrue();
            }
            boolean enabled = List.of("runtime","knowledge","model").contains(domain);
            var online = new OnlineData(db, domain, enabled, true);
            if (!enabled) continue;
            String user = base + "_online_" + domain;
            String key = domain.equals("runtime") ? password :
                    System.getenv("CW_ONLINE_" + domain.toUpperCase(java.util.Locale.ROOT) + "_DB_PASSWORD");
            try (var hot = online.onlineStore(url + "_online", user, key, 1)) {
                assertThat(hot.jdbc().queryForObject("select current_user", String.class)).isEqualTo(user);
            }
        }
    }
}
