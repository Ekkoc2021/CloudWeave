package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class ProbeRegistryTest {
    @Test
    void rejectsAmbiguousReplies() {
        for (String s :
                List.of(
                        "",
                        "{}",
                        "[]",
                        "{\"a\":1,\"a\":2}",
                        "{\"a\":{\"x\":1,\"x\":2}}",
                        "{}{}",
                        "null",
                        "{} trailing",
                        " ".repeat(16001))) {
            if (s.equals("{}")) assertTrue(ProbeRegistry.parse(s).isObject());
            else assertThrows(Fault.class, () -> ProbeRegistry.parse(s));
        }
    }

    @Test
    void isolatedRuntimeRecognizesEveryEvaluationPrompt() {
        var registry = new ProbeRegistry(List.of(new SemanticProbe(), new AttributionProbe()));
        for (var module : registry.modules())
            assertEquals(registry.system(module.kind()), ProbePrompts.system(module.kind()));
        assertThrows(Fault.class, () -> ProbePrompts.system("custom"));
        assertThrows(Fault.class, () -> ProbePrompts.system(null));
    }

    @Test
    void promptsBelongToRegisteredKindsOnly() {
        var semantic = new SemanticProbe();
        var registry = new ProbeRegistry(List.of(semantic));
        assertTrue(registry.system("SEMANTIC").startsWith("CW_PROBE_SEMANTIC\n"));
        assertThrows(Fault.class, () -> registry.system("custom"));
        assertThrows(
                IllegalStateException.class, () -> new ProbeRegistry(List.of(semantic, semantic)));
    }
}
