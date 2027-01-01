package io.cloudweave.projection;

import io.cloudweave.domain.v1.*;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.DomainApplication;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** Accept mutations only from the owning service. Replays and out-of-order messages are harmless. */
@Configuration(proxyBeanMethods = false)
public class AccessReceiver {
    @Bean
    ServiceBean<AccessProjection> visibility(ApplicationContext context, Channel channel,
            JdbcTemplate db, TransactionTemplate tx) {
        return DomainApplication.expose(context, AccessProjection.class,
                new DubboAccessProjectionTriple.AccessProjectionImplBase() {
            @Override
            public Reply flow(Call request) {
                return channel.serve(request, "runtime.flowAccess", Set.of("studio"),
                        Visibility.Flow.class, q -> {
                            db.update("""
                                    insert into cw_flow_access(project,flow_key,enabled,revision) values(?,?,?,?)
                                    on conflict(project,flow_key) do update set
                                        enabled=excluded.enabled,revision=excluded.revision
                                    where cw_flow_access.revision<excluded.revision
                                    """, q.project(), q.key(), q.enabled(), q.revision());
                            return true;
                        });
            }

            @Override
            public Reply sources(Call request) {
                return channel.serve(request, "runtime.sourcesAccess", Set.of("knowledge"),
                        Visibility.Sources.class, q -> tx.execute(status -> {
                            save(q, q.retired(), false);
                            save(q, q.activated(), true);
                            return true;
                        }));
            }

            private void save(Visibility.Sources q, List<UUID> ids, boolean active) {
                if (ids.isEmpty()) return;
                db.batchUpdate("""
                        insert into cw_source_access(project,source_id,active,version) values(?,?,?,?)
                        on conflict(project,source_id) do update set active=excluded.active,version=excluded.version
                        where cw_source_access.version<excluded.version
                        """, ids, 256, (ps, id) -> {
                    ps.setString(1, q.project());
                    ps.setObject(2, id);
                    ps.setBoolean(3, active);
                    ps.setLong(4, q.revision());
                });
            }
        });
    }
}
