package io.cloudweave.production;

import io.cloudweave.identity.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DrainPathTest {
    @Test
    void blocksNewSubmissionsButKeepsCursorAndCancellationAvailable() throws Exception {
        var caller = mock(Actor.class);
        when(caller.project()).thenReturn("operators");
        var filter = new Drain(mock(), mock(), "operators", mock(), mock(), mock());
        var id = filter.view(caller).instance();
        filter.change(caller, new Drain.Change(id, true));
        for (String path : List.of("/v1/agents/a/invoke", "/v1/agents/a/runs", "/v1/gateway/runs",
                "/v1/workflows/a/runs", "/v1/knowledge-bases/a/search")) {
            var response = new MockHttpServletResponse();
            filter.doFilterInternal(new MockHttpServletRequest("POST", path), response, (req, res) -> fail());
            assertEquals(503, response.getStatus());
            assertEquals("3", response.getHeader("Retry-After"));
        }
        assertPasses(filter, "GET", "/v1/runs/old/events");
        assertPasses(filter, "POST", "/v1/runs/old/cancel");
        filter.change(caller, new Drain.Change(id, false));
        assertPasses(filter, "POST", "/v1/agents/a/invoke");
    }

    private static void assertPasses(Drain filter, String method, String path) throws Exception {
        var passed = new AtomicBoolean();
        filter.doFilterInternal(new MockHttpServletRequest(method, path),
                new MockHttpServletResponse(), (req, res) -> passed.set(true));
        assertTrue(passed.get());
    }
}
