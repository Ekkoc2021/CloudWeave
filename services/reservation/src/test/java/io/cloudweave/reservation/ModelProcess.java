package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.UUID;

/** Separate JVM with the real Model action and pool. A private pipe isolates TCC tests from RPC adapters. */
public final class ModelProcess {
    public static void main(String[] args) throws Exception {
        try (var app = Fixture.application(false).run();
             var reader = new BufferedReader(new InputStreamReader(System.in))) {
            var service = app.getBean(ModelReservations.class);
            if (!app.getBeansOfType(RuntimeSlot.class).isEmpty()) throw new AssertionError("Wrong action registered");
            System.out.println("CW=started");
            for (String line; (line = reader.readLine()) != null && !line.equals("stop"); ) {
                String[] parts = line.split(" ");
                String project = parts[1];
                UUID run = UUID.fromString(parts[2]);
                String xid = parts[3];
                boolean answer = switch (parts[0]) {
                    case "prepare" -> {
                        RootContext.bind(xid);
                        try {
                            yield service.prepare(project, run, Long.parseLong(parts[4]));
                        } finally {
                            RootContext.unbind();
                        }
                    }
                    case "ready" -> service.ready(project, run, xid);
                    case "release" -> service.release(project, run, xid);
                    default -> throw new IllegalArgumentException("Unsupported operation");
                };
                System.out.println("CW=" + answer);
            }
        }
    }
}
