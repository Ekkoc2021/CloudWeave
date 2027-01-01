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
    void cancel(Reservation ticket, long elapsedMs, String proof);

    record Book(Request request, Reservation previous) {}
    record Refusal(UUID ticket, String project, String model) {
        public static Refusal of(Reservation ticket) {
            return new Refusal(ticket.id(), ticket.request().project(), ticket.request().model());
        }
    }
    record Settlement(Reservation ticket, int input, int output, boolean reported, boolean ok, long elapsedMs,
                      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                      String refusal) {
        public Settlement(Reservation ticket, int input, int output, boolean reported, boolean ok, long elapsedMs) {
            this(ticket, input, output, reported, ok, elapsedMs, null);
        }
    }
    record Rate(String project, long revision, Quota quota) {}
}
