package io.cloudweave.governance;

import java.time.LocalDate;
import java.util.UUID;

public interface BillingPort {
    public record Request(
            String project, UUID runId, String origin, String model, int input, int output) {}

    public record Reservation(
            UUID id,
            Request request,
            Quota.Rate rate,
            LocalDate day,
            long reserved,
            String denial,
            boolean downgrade) {}

    Reservation reserve(Request request, Reservation previous);
    void settle(Reservation ticket, int input, int output, boolean reported, boolean ok, long elapsedMs);

    record Book(Request request, Reservation previous) {}
    record Settlement(Reservation ticket, int input, int output, boolean reported, boolean ok, long elapsedMs) {}
    record Rate(String project, long revision, Quota quota) {}
}
