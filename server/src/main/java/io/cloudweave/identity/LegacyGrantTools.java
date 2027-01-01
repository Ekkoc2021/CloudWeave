package io.cloudweave.identity;

import io.cloudweave.tool.ToolCatalog;
import org.springframework.stereotype.Component;
import java.util.Set;

@Component
record LegacyGrantTools(ToolCatalog tools) implements GrantTools {
    @Override
    public Set<String> allowed(Actor actor) {
        return Set.copyOf(tools.allowed(actor));
    }
}
