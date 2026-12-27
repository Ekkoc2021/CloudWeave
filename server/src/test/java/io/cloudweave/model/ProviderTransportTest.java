package io.cloudweave.model;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.resilience.ResiliencePolicy.Failure;

import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import java.io.EOFException;
import java.net.URI;

class ProviderTransportTest {
    @Test
    void eofBeforeHeadersIsTransportButDecoderFailureIsNot() {
        var eof = new EOFException();
        var request =
                new WebClientRequestException(
                        eof,
                        HttpMethod.POST,
                        URI.create("https://example.invalid/"),
                        new HttpHeaders());
        assertEquals(
                Failure.CONNECTION,
                ProviderErrors.classify(new RuntimeException(request)).reason());
        assertNull(ProviderErrors.classify(eof).reason());
    }
}
