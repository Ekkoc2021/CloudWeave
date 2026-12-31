package io.cloudweave.telemetry;

import io.cloudweave.common.Fault;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Worker.execute runs on a fresh virtual thread. Its observation begins and ends on that thread. */
@Component
final class WorkerTrace implements ObservationHandler<Observation.Context> {
    private final DomainTelemetry telemetry;

    WorkerTrace(DomainTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return "cw.worker.run".equals(context.getName());
    }

    @Override
    public void onStart(Observation.Context context) {
        var run = context.getHighCardinalityKeyValue("cw.run.id");
        if (run == null) return;
        try {
            context.put(WorkerTrace.class, telemetry.worker(UUID.fromString(run.getValue())));
        } catch (IllegalArgumentException invalid) {
            // Never record arbitrary text from context fields.
        }
    }

    @Override
    public void onStop(Observation.Context context) {
        DomainTelemetry.Span current = context.get(WorkerTrace.class);
        if (current == null) return;
        try (current) {
            Throwable error = context.getError();
            current.finish(error == null ? 200 : error instanceof Fault fault ? fault.status : 500);
        }
    }
}
