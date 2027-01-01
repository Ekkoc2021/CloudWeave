package io.cloudweave.operations;

import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.DubboToolQueueTriple;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.domain.v1.ToolQueue;
import io.cloudweave.transport.Channel;
import io.cloudweave.transport.DomainApplication;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "cw.isolated.enabled", havingValue = "true")
public class ToolQueueEndpoint {
    @Bean
    ServiceBean<ToolQueue> toolQueueRpc(ApplicationContext context, Channel channel, JdbcTemplate local) {
        return DomainApplication.expose(context, ToolQueue.class,
                new DubboToolQueueTriple.ToolQueueImplBase() {
                    @Override
                    public Reply pull(Call request) {
                        return channel.serve(request, "tool.inboxPull", Set.of("iam"), Integer.class, limit -> {
                            if (limit == null || limit < 1 || limit > 150) throw Fault.invalid("待办批次超限");
                            return new WorkFeed.Batch(local.query("""
                                    select id, project, ref, item::text from cw_work_outbox order by id limit ?
                                    """, (row, n) -> new WorkFeed.Update(row.getLong(1), row.getString(2),
                                    row.getString(3), row.getString(4)), limit));
                        });
                    }

                    @Override
                    public Reply ack(Call request) {
                        return channel.serve(request, "tool.inboxAck", Set.of("iam"), long[].class, ids -> {
                            if (ids == null || ids.length > 150 || Arrays.stream(ids).anyMatch(id -> id < 1))
                                throw Fault.invalid("待办确认超限");
                            if (ids.length != 0)
                                local.update("delete from cw_work_outbox where id = any(?)",
                                        ps -> ps.setArray(1, ps.getConnection().createArrayOf("int8",
                                                Arrays.stream(ids).boxed().toArray(Long[]::new))));
                            return true;
                        });
                    }
                });
    }
}
