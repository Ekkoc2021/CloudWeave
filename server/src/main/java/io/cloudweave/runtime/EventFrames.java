package io.cloudweave.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** The synchronous fast path and live SSE writer use exactly the same event representation. */
final class EventFrames {
    private static final int MAX_INLINE_BYTES = 16 * 1024;

    private EventFrames() {}

    static byte[] encode(Run.Event e) {
        return ("id: " + e.seq() + "\nevent: " + e.kind() + "\ndata: " + e.data() + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    static Optional<byte[]> inline(RunStore.Page page, int limit) {
        if (!page.terminal() || page.events().isEmpty() || page.events().size() > limit)
            return Optional.empty();
        var out = new ByteArrayOutputStream();
        for (var event : page.events()) {
            if (event.data().length() > MAX_INLINE_BYTES) return Optional.empty();
            var bytes = encode(event);
            if (out.size() + bytes.length > MAX_INLINE_BYTES) return Optional.empty();
            out.writeBytes(bytes);
        }
        return Optional.of(out.toByteArray());
    }
}
