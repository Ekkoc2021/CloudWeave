package io.cloudweave.model;

import io.cloudweave.common.Fault;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded dimensions only. No credential, project, text, error message or wire identifiers. */
@Component
final class PoolTelemetry {
    private final MeterRegistry meters;

    PoolTelemetry(MeterRegistry meters) { this.meters = meters; }

    Attempt begin(ModelProfile.Kind kind, boolean assessment) {
        return new Attempt(Tags.of("kind", kind.name(), "lane", assessment ? "assessment" : "online"));
    }

    final class Attempt {
        private final Tags tags;
        private final long start = System.nanoTime();
        private final AtomicBoolean first = new AtomicBoolean();
        private long sent;
        private String outcome = "ok";

        private Attempt(Tags tags) { this.tags = tags; }

        void dispatch() {
            sent = System.nanoTime();
            record("cw.provider.select", tags, sent - start);
        }

        boolean dispatched() { return sent != 0; }

        void firstAnswer() {
            if (first.compareAndSet(false, true))
                record("cw.provider.first.answer", tags, System.nanoTime() - start);
        }

        void failed(RuntimeException failure) {
            if (dispatched()) {
                outcome = "provider_or_delivery_error";
            } else if (failure instanceof Fault f && f.status == 429) {
                outcome = "full";
            } else {
                outcome = "unavailable";
            }
        }

        void finish() {
            long end = System.nanoTime();
            var result = tags.and("outcome", outcome);
            record("cw.provider.total", result, end - start);
            if (dispatched()) record("cw.provider.upstream", result, end - sent);
        }

        private void record(String meter, Tags dimensions, long nanos) {
            meters.timer(meter, dimensions).record(nanos, TimeUnit.NANOSECONDS);
        }
    }
}
