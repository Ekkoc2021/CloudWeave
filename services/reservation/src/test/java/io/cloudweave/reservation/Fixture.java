package io.cloudweave.reservation;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.sql.SQLException;
import java.util.Map;

final class Fixture {
    private Fixture() {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = FlywayAutoConfiguration.class)
    @Import(ModelReservationsConfig.class)
    static class Model {}

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = FlywayAutoConfiguration.class)
    @Import(RuntimeReservationsConfig.class)
    @EnableScheduling
    static class Runtime {
        @Bean(destroyMethod = "destroy")
        SingleConnectionDataSource primary() throws SQLException {
            var db = new SingleConnectionDataSource(url("r"), "cw_tcc_test_r", password("r"), true);
            try (var statement = db.getConnection().createStatement()) {
                statement.execute("create temporary table cw_run(id uuid primary key,project text,status text)");
            }
            return db;
        }
    }

    static String url(String suffix) {
        int port = Integer.parseInt(System.getenv("CW_RESERVATION_TEST_PG_PORT"));
        return "jdbc:postgresql://127.0.0.1:" + port + "/cw_tcc_test_" + suffix;
    }

    static String password(String suffix) {
        return System.getenv("CW_RESERVATION_TEST_" + suffix.toUpperCase(java.util.Locale.ROOT) + "_PASSWORD");
    }

    static SpringApplicationBuilder application(boolean runtime) {
        String role = runtime ? "runtime" : "model";
        String suffix = runtime ? "r" : "m";
        String app = "cw-tcc-test-" + role;
        int tcPort = Integer.parseInt(System.getenv("CW_RESERVATION_TEST_TC_PORT"));
        var result = new SpringApplicationBuilder(runtime ? Runtime.class : Model.class)
                .web(WebApplicationType.NONE)
                .properties(Map.of(
                        "spring.application.name", app,
                        "spring.main.banner-mode", "off",
                        "logging.level.root", "WARN",
                        "seata.enabled", "true",
                        "seata.application-id", app,
                        "seata.tx-service-group", "cw_probe_group",
                        "seata.enable-auto-data-source-proxy", "false",
                        "seata.registry.type", "file",
                        "seata.config.type", "file",
                        "seata.service.vgroup-mapping.cw_probe_group", "default"))
                .properties(Map.of(
                        "seata.service.grouplist.default", "127.0.0.1:" + tcPort,
                        "cw.reservation.role", role,
                        "cw.reservation.capacity", runtime ? "1" : "8",
                        "cw.reservation.url", url(suffix),
                        "cw.reservation.username", "cw_tcc_test_" + suffix,
                        "cw.reservation.password", password(suffix),
                        "cw.reservation.recovery-ms", "600000"));
        if (!runtime) result.properties("spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration");
        return result;
    }
}
