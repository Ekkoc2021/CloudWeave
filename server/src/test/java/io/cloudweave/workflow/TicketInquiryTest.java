package io.cloudweave.workflow;

import static io.cloudweave.workflow.TicketInquirySettings.Protocol.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

class TicketInquiryTest {
    private static final String TEST_CREDENTIAL = "t".repeat(40);
    private static final String ENDPOINT = "https://example.invalid/queries";

    private TicketInquirySettings.Destination destination(String uri) {
        return new TicketInquirySettings.Destination(
                "line-a", URI.create(uri), TEST_CREDENTIAL, Set.of("WO-1"), DIRECT, 200, 1, 2, 15);
    }

    @Test
    void requireExplicitOrdersAndSeparateService() {
        for (String bad :
                List.of(
                        "http://example.invalid/orders",
                        ENDPOINT + "?p=x",
                        ENDPOINT + "/..",
                        ENDPOINT + "#id",
                        "https://user@example.invalid/orders"))
            assertThrows(IllegalArgumentException.class, () -> destination(bad));
        var good = destination(ENDPOINT);
        assertFalse(good.toString().contains(TEST_CREDENTIAL));
        assertThrows(
                IllegalArgumentException.class,
                () -> new TicketInquirySettings(List.of(good, good)));
        var settings = new TicketInquirySettings(List.of(good));
        for (var write :
                List.of(
                        new TicketGateway.Binding(
                                "line-a",
                                URI.create("https://elsewhere.invalid/tickets"),
                                TEST_CREDENTIAL),
                        new TicketGateway.Binding(
                                "line-b",
                                URI.create("https://EXAMPLE.invalid:443/tickets"),
                                TEST_CREDENTIAL)))
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new TicketInquiries(
                                    settings,
                                    new TicketGateway.Settings(List.of(write)),
                                    null,
                                    null,
                                    null,
                                    null));
    }

    @Test
    void decodeOnlyKnownStatesForTheRequestedTicket() throws Exception {
        var client = new HttpTicketInquiry(new TicketInquirySettings(null), new ObjectMapper());
        try {
            String plain = "{\"ticket\":\"WO-1\",\"version\":2,\"status\":\"OPEN\"}";
            String nested =
                    "{\"code\":\"OK\",\"data\":{\"orderNo\":\"WO-1\",\"revision\":2,\"state\":\"OPEN\"}}";
            var result = client.decode(DIRECT, "WO-1", bytes(plain));
            assertEquals(
                    new TicketInquiryPort.Snapshot("WO-1", 2, TicketInquiryPort.State.OPEN),
                    result);
            assertEquals(result, client.decode(ENVELOPE, "WO-1", bytes(nested)));
            for (String invalid :
                    List.of(
                            plain.replace("WO-1", "WO-2"),
                            plain.replace("OPEN", "OTHER"),
                            plain.replace("2", "0"),
                            plain.replace("2", "2.0"),
                            nested))
                assertThrows(Fault.class, () -> client.decode(DIRECT, "WO-1", bytes(invalid)));
            assertThrows(
                    IOException.class, () -> client.decode(DIRECT, "WO-1", bytes(plain + plain)));
            assertThrows(
                    IOException.class,
                    () ->
                            client.decode(
                                    DIRECT, "WO-1", bytes(plain.replace("2", "1,\"version\":2"))));
        } finally {
            client.close();
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
