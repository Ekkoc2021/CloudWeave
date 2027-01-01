package io.cloudweave.runtime;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.CatalogPort;
import io.cloudweave.cluster.OnlineStore;
import io.cloudweave.common.Json;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Only approved immutable specs. No actor, authorization, draft, provider key or prompt input. */
@Component
@ConditionalOnProperty(name = "cw.online.enabled", havingValue = "true")
record ReleaseSnapshots(OnlineStore online, Json json) {
    CatalogPort.Published find(String project, String key, UUID id) {
        return online.jdbc().query("""
                select spec from online.cw_release_snapshot
                where project=? and agent_key=? and release_id=?
                """, (row, n) -> new CatalogPort.Published(id, json.read(row.getString(1), AgentSpec.class)),
                project, key, id).stream().findFirst().orElse(null);
    }

    void remember(String project, String key, CatalogPort.Published version) {
        String spec = json.write(version.spec());
        int inserted = online.jdbc().update("""
                insert into online.cw_release_snapshot(project,agent_key,release_id,spec)
                values (?,?,?,?::jsonb) on conflict do nothing
                """, project, key, version.id(), spec);
        if (inserted == 0 && !Boolean.TRUE.equals(online.jdbc().queryForObject("""
                select exists(select from online.cw_release_snapshot
                where project=? and agent_key=? and release_id=? and spec=?::jsonb)
                """, Boolean.class, project, key, version.id(), spec))) {
            throw new IllegalStateException("Pinned release conflicts with stored snapshot");
        }
    }
}
