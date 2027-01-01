package io.cloudweave.knowledge;

import io.cloudweave.identity.GrantCatalog;
import io.cloudweave.identity.GrantDocuments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
final class LocalGrantDocuments implements GrantDocuments {
    private final JdbcTemplate db;

    LocalGrantDocuments(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public boolean available(GrantCatalog.Request request) {
        if (request.keys().isEmpty()) return true;
        return Boolean.TRUE.equals(db.queryForObject("""
                select not exists (
                    select 1 from unnest(?::text[]) as d(value)
                    where not exists (select 1 from cw_chunk where project=? and active
                        and kb=split_part(d.value,'/',1) and document_key=split_part(d.value,'/',2)))
                """, Boolean.class, request.keys().toArray(String[]::new), request.project()));
    }
}
