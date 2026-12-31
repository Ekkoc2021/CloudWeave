package io.cloudweave.telemetry;

import org.slf4j.MDC;

import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/** The only propagated value is W3C traceparent v00. No baggage, tenant or actor is trusted. */
record TraceContext(String traceId, String spanId, String parentId, boolean sampled) {
    private static final Pattern PARENT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final Pattern REQUEST = Pattern.compile("[0-9a-f]{32}");
    private static final String CARRIER = "cwTraceparent";

    static TraceContext create(String incoming, String requestId, double rate, boolean signed) {
        var parent = PARENT.matcher(incoming == null ? "" : incoming);
        if (parent.matches() && nonzero(parent.group(1)) && nonzero(parent.group(2))) {
            // A public caller may opt out, but cannot force logging above our local sample rate.
            boolean requested = (Integer.parseInt(parent.group(3), 16) & 1) == 1;
            return new TraceContext(parent.group(1), span(), parent.group(2),
                    requested && (signed || ThreadLocalRandom.current().nextDouble() < rate));
        }
        String traceId = requestId != null && REQUEST.matcher(requestId).matches() && nonzero(requestId)
                ? requestId : UUID.randomUUID().toString().replace("-", "");
        return new TraceContext(traceId, span(), "", ThreadLocalRandom.current().nextDouble() < rate);
    }

    private static boolean nonzero(String value) {
        return !value.chars().allMatch(c -> c == '0');
    }

    private static String span() {
        long id;
        do { id = ThreadLocalRandom.current().nextLong(); } while (id == 0);
        return HexFormat.of().toHexDigits(id);
    }

    String header() {
        return "00-" + traceId + "-" + spanId + (sampled ? "-01" : "-00");
    }

    static String current() {
        var value = MDC.get(CARRIER);
        return value == null ? "" : value;
    }

    Scope activate() {
        String previous = MDC.get(CARRIER);
        MDC.put(CARRIER, header());
        return () -> {
            if (previous == null) MDC.remove(CARRIER);
            else MDC.put(CARRIER, previous);
        };
    }

    interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
