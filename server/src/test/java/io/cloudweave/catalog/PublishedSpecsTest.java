package io.cloudweave.catalog;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Json;

import org.junit.jupiter.api.Test;

import java.util.UUID;

class PublishedSpecsTest {
    @Test
    void aCollisionOrAChangedBodyCanNeverReuseAnotherSpec() {
        var specs = new PublishedSpecs(new Json(new ObjectMapper()));
        var a = new UUID(0, 1);
        var b = new UUID(0, 257);
        String body = "{\"name\":\"one\",\"tools\":[\"current_date\"]}";
        var first = specs.decode(a, body);
        assertSame(first, specs.decode(a, body));
        assertThrows(UnsupportedOperationException.class, () -> first.tools().clear());
        assertNotSame(first, specs.decode(b, body));
        assertEquals("two", specs.decode(b, body.replace("one", "two")).name());
        assertEquals("one", specs.decode(a, body).name());
    }
}
