package io.cloudweave.catalog;

import io.cloudweave.identity.GrantCatalog;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
final class LocalGrantCatalog implements GrantCatalog {
    private final JdbcTemplate db;

    LocalGrantCatalog(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public Batch published(Request request) {
        if (request.keys().isEmpty()) return new Batch(Map.of());
        return db.query("""
                select agent_key,active_id,deployment_version from cw_agent
                where project=? and agent_key=any(?)
                """, rs -> {
                    Map<String, Published> values = new HashMap<>();
                    while (rs.next()) {
                        values.put(rs.getString(1), new Published(rs.getObject(2, UUID.class), rs.getLong(3)));
                    }
                    return new Batch(values);
                }, request.project(), request.keys().toArray(String[]::new));
    }
}
