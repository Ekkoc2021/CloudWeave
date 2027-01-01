package io.cloudweave.model;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.registry.RegistryPort;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

class PoolCatalogTest {
    static final Actor OWNER = new Actor("lab","cli","owner", true, Set.of(), Set.of());
    static final PoolProperties.Group GROUP = new PoolProperties.Group(
            "quota", "chat", Set.of("lab", "other"), 2, 10, 50000, 20, 0, 0);
    static final String MASTER = Base64.getEncoder().encodeToString(new byte[32]);
    private final RegistryPort registry = mock(RegistryPort.class);
    private final PoolCatalog catalog = new PoolCatalog(registry, new PoolProperties(MASTER, List.of(GROUP)));
    private RegistryPort.Item<PoolRevision> state;

    private PoolCatalog.Update update(long version, String value) {
        return new PoolCatalog.Update(version, PoolRevision.Strategy.LEAST_BUSY,
                List.of(new PoolCatalog.Edit("line", "quota", 40, true, value)));
    }

    @Test void rotationAndRevisionAreBoundToOwnerAndNeverReturnCiphertext() throws Exception {
        var kind = RegistryPort.Kind.MODEL_POOL;
        when(registry.list(OWNER,kind,PoolRevision.class)).thenAnswer(x -> state == null ? List.of() : List.of(state));
        when(registry.save(eq(OWNER),eq(kind),eq("project"),any(),eq(PoolRevision.class))).thenAnswer(x -> {
            RegistryPort.Change<PoolRevision> change = x.getArgument(3);
            long n = change.expectedRevision()+1;
            return state = new RegistryPort.Item<>("project",n,n,true,change.config(),Instant.now(),"owner");
        });
        var api = new PoolApi(catalog);
        var json = new ObjectMapper().writeValueAsString(api.save(OWNER, update(0,"sensitive-value")));
        assertFalse(json.contains("other") || json.contains("sealed") || json.contains("sensitive-value"));
        var first = state.config().entries().getFirst();
        assertFalse(first.sealed().contains("sensitive-value"));
        assertThrows(Fault.class, () -> catalog.open("other",GROUP,first));
        assertThrows(Fault.class, () -> catalog.save(OWNER,update(0,"stale")));
        api.save(OWNER,update(1,""));
        assertEquals(first.sealed(),state.config().entries().getFirst().sealed());
        api.save(OWNER,update(2,"rotated"));
        assertEquals("rotated",catalog.open("lab", GROUP,state.config().entries().getFirst()));
        assertEquals(3, api.read(OWNER).revision());
        assertTrue(api.save(OWNER,new PoolCatalog.Update(3,PoolRevision.Strategy.PRIORITY,List.of())).entries().isEmpty());
    }

    @Test void rejectInvalidOrDuplicateSecretsAndUnknownGroups() {
        var edit = new PoolCatalog.Edit("line2","quota",80,true,"value");
        var same = new PoolCatalog.Update(0,PoolRevision.Strategy.PRIORITY,
                List.of(edit,update(0,"value").entries().getFirst()));
        assertThrows(Fault.class, () -> catalog.save(OWNER,same));
        assertThrows(Fault.class, () -> catalog.save(OWNER,update(0,"")));
        assertThrows(Fault.class, () -> catalog.save(OWNER,update(0,"bad\r\nvalue")));
        var foreign = new PoolCatalog.Edit("line2","foreign",80,true,"key");
        assertThrows(Fault.class, () -> catalog.save(OWNER,new PoolCatalog.Update(0,same.strategy(),List.of(foreign))));
        assertThrows(IllegalArgumentException.class, () -> new CredentialVault("invalid"));
    }

    @Test void noReadOrWriteForOrdinaryMembers() {
        var user = new Actor("lab","cli","staff",false,Set.of(),Set.of());
        assertThrows(Fault.class, () -> catalog.read(user));
        assertThrows(Fault.class, () -> catalog.save(user,update(0,"key")));
        verifyNoInteractions(registry);
    }
}
