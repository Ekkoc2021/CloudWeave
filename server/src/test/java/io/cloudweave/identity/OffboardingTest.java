package io.cloudweave.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;

import java.util.List;

class OffboardingTest {
    private final String name = "line-agent";

    @Test
    void exactConfirmationAndVersionBoundPreview() {
        var current =
                new Offboarding.Impact(
                        name, "林晓", 2, false, 0, 0, List.of(), List.of(), List.of(), List.of(),
                        "x");
        var proof = new Offboarding.Confirm(name, 2, "x", name, "离职工单 WX-1");
        proof.verify(current);
        assertEquals("离职工单 WX-1", proof.checkedReason());
        assertThrows(
                Fault.class,
                () -> new Offboarding.Confirm(name, 2, "old", name, "测试离职").verify(current));
        assertThrows(
                Fault.class,
                () -> new Offboarding.Confirm(name, 1, "x", name, "测试离职").verify(current));
        assertThrows(
                Fault.class,
                () -> new Offboarding.Confirm(name, 2, "x", "other", "测试离职").checkedReason());
        assertThrows(
                Fault.class,
                () -> new Offboarding.Confirm(name, 2, "x", name, "a\nbcd").checkedReason());
    }

    @Test
    void onlyExplicitFalseMayTriggerDeparture() throws Exception {
        var mapper = new ObjectMapper();
        String payload =
                """
                {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
                 "Operations":[{"op":"Replace","path":"active","value":false}]}
                """;
        ScimApi.validateDeparture(mapper.readTree(payload));
        ScimApi.validateDeparture(
                mapper.readTree(
                        payload.replace(
                                "\"path\":\"active\",\"value\":false",
                                "\"value\":{\"active\":false}")));
        for (String invalid : List.of("true", "\"false\"", "null", "0", "{\"active\":false}")) {
            var json = mapper.readTree(payload.replace("false", invalid));
            assertThrows(Fault.class, () -> ScimApi.validateDeparture(json));
        }
        assertThrows(
                Fault.class,
                () ->
                        ScimApi.validateDeparture(
                                mapper.readTree(payload.replace("active", "enabled"))));
    }

    @Test
    void disabledByDefaultAndIsolatedFromConsoleSecrets() {
        var federation = new FederationSettings(null, null);
        var disabled = new ScimSecurity("", "", "", "", null, federation);
        assertThrows(BadOpaqueTokenException.class, () -> disabled.authenticate("anything"));
        var key = "p".repeat(48);
        String issuer = "https://directory.example.test";
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScimSecurity(key, issuer, key, "", null, federation));
        var instance = new ScimSecurity(key, issuer, "", "", mock(Access.class), federation);
        assertThrows(BadOpaqueTokenException.class, () -> instance.authenticate(key + "x"));
        assertEquals(
                "SCIM",
                instance.authenticate(key).getAuthorities().iterator().next().getAuthority());
    }
}
