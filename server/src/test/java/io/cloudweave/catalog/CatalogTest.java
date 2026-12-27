package io.cloudweave.catalog;

import io.cloudweave.identity.Actor;
import io.cloudweave.common.Fault;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class CatalogTest {
    @Test void rejectsUnknownBindings() {
        var spec = new AgentSpec("a","","test", AgentSpec.Mode.CHAT,null,1,0,10,List.of("unexpected"),"");
        assertThatThrownBy(spec::check).isInstanceOf(Fault.class);
    }
    @Test void projectGrantDoesNotImplyAdmin() {
        var who = new Actor("line","app","me",false,Set.of("one"),Set.of("kb"));
        assertThat(who.canUse("two")).isFalse();
        assertThat(who.canRead("kb")).isTrue();
        assertThatThrownBy(who::manage).isInstanceOf(Fault.class);
    }
}
