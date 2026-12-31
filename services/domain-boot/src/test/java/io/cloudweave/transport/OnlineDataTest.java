package io.cloudweave.transport;

import io.cloudweave.cluster.OnlineStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlineDataTest {
    @Test
    void failClosedWhenTheOnlineSwitchAndPrimaryFenceDisagree() {
        var primary = mock(JdbcTemplate.class);
        when(primary.queryForMap(anyString()))
                .thenReturn(Map.of("db", "cw_lab", "frozen", true, "fences", 2));
        assertThatThrownBy(() -> new OnlineData(primary, "runtime", false))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OnlineData(primary, "iam", true))
                .isInstanceOf(IllegalStateException.class);
        var config = new OnlineData(primary, "runtime", true);
        var url = "jdbc:postgresql://127.0.0.1:58487/cw_lab_online";
        assertThatThrownBy(() -> config.onlineStore(url, "cw_lab_online_tool", "dummy", 4))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> config.onlineStore(url + "?options=x", "cw_lab_online_runtime", "dummy", 4))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> config.onlineStore(url, "cw_lab_online_runtime", "dummy", 17))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CW_ONLINE_TEST_DB", matches = "cw_schema_105[a-z0-9_]{1,22}")
    void onlyTheManagementPoolIsVisibleAndItsRollbackDoesNotReleaseOnlineReservations() {
        var db = System.getenv("CW_ONLINE_TEST_DB");
        var url = "jdbc:postgresql://127.0.0.1:" + Integer.parseInt(
                System.getenv().getOrDefault("CW_DB_PORT", "58487")) + "/" + db;
        var data = new DriverManagerDataSource(url, db + "_knowledge", System.getenv("CW_KNOWLEDGE_DB_PASSWORD"));
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "cw.domain", "knowledge", "cw.online.enabled", "true", "cw.online.url", url + "_online",
                    "cw.online.username", db + "_online_knowledge",
                    "cw.online.password", System.getenv("CW_ONLINE_KNOWLEDGE_PASSWORD"))));
            ctx.registerBean(DataSource.class, () -> data);
            ctx.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(data));
            ctx.registerBean(JdbcTransactionManager.class, () -> new JdbcTransactionManager(data));
            ctx.register(OnlineData.class);
            ctx.refresh();
            assertThat(ctx.getBeansOfType(DataSource.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(PlatformTransactionManager.class)).hasSize(1);
            var online = ctx.getBean(OnlineStore.class);
            var primary = new TransactionTemplate(ctx.getBean(PlatformTransactionManager.class));
            var project = UUID.randomUUID().toString();
            primary.executeWithoutResult(status -> {
                online.transaction(() -> online.jdbc().update("""
                        insert into cw_library_charge(project,kb,searched,tokens) values(?,'a',true,8)
                        """, project));
                status.setRollbackOnly();
            });
            assertThat(online.jdbc().update("delete from cw_library_charge where project=?", project)).isOne();
        }
    }
}
