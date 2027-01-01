package io.cloudweave.catalog;

import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.identity.GrantCatalog;
import io.cloudweave.transport.Channel;
import org.springframework.stereotype.Component;
import java.util.Set;

@Component
record PublishedDirectory(Channel channel, GrantCatalog catalog) {
    Reply published(Call request) {
        return channel.serve(request, "studio.published", Set.of("iam", "tool"),
                GrantCatalog.Request.class, catalog::published);
    }
}
