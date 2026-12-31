package io.cloudweave.governance;

import com.zaxxer.hikari.HikariDataSource;

import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.sql.*;

/** Keep the Boot Hikari settings, native metrics and dedicated LISTEN connection. */
public final class MeasuredPool extends HikariDataSource {
    @Override
    public Connection getConnection() throws SQLException {
        long start = System.nanoTime();
        try {
            return super.getConnection();
        } finally {
            RunProbe.connection(System.nanoTime() - start);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PoolConfiguration {
        @Bean
        @ConfigurationProperties("spring.datasource.hikari")
        MeasuredPool dataSource(DataSourceProperties props) {
            var pool = new MeasuredPool();
            pool.setJdbcUrl(props.determineUrl());
            pool.setUsername(props.determineUsername());
            pool.setPassword(props.determinePassword());
            pool.setDriverClassName(props.determineDriverClassName());
            return pool;
        }
    }
}
