package io.cloudweave.governance;

import io.cloudweave.common.Fault;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;

/** Rebind a received ticket to its durable reservation before accepting a settlement. */
@Service
public record InferenceMeter(BillingPort ledger, JdbcTemplate db) {
    public BillingPort.Reservation book(BillingPort.Book command) {
        var request = command == null ? null : command.request();
        if (request == null || request.project() == null || request.project().isBlank()
                || request.model() == null || request.origin() == null
                || request.input() < 0 || request.output() < 0
                || (long) request.input() + request.output() >= 100_000_000L)
            throw Fault.invalid("模型预留参数无效");
        var previous = command.previous();
        if (previous != null && (previous.denial() == null || previous.request() == null
                || !java.util.Set.of("TPM_LIMIT", "COST_LIMIT", "PRICE_MISSING").contains(previous.denial())
                || !request.project().equals(previous.request().project())
                || !Objects.equals(request.runId(), previous.request().runId())
                || !matches(previous, true))) throw Fault.forbidden();
        return ledger.reserve(request, previous);
    }

    public void settle(BillingPort.Settlement command) {
        settle(command, (proof, expected) -> false);
    }

    void settle(BillingPort.Settlement command,
                java.util.function.BiPredicate<String, BillingPort.Refusal> verifies) {
        var ticket = command == null ? null : command.ticket();
        if (ticket == null || ticket.request() == null || ticket.denial() != null || command.elapsedMs() < 0)
            throw Fault.forbidden();
        if (command.refusal() != null) {
            if (command.ok() || command.reported() || command.input() != 0 || command.output() != 0
                    || !verifies.test(command.refusal(), BillingPort.Refusal.of(ticket)) || !matches(ticket, false))
                throw Fault.forbidden();
            ledger.cancel(ticket, command.elapsedMs(), command.refusal());
            return;
        }
        if (command.input() < 0 || command.output() < 0 || command.reported() && command.input() == 0
                || (!command.reported() && (command.input() != ticket.request().input()
                        || command.output() != ticket.request().output()))
                || (long) command.input() + command.output() >= 100_000_000L
                || !matches(ticket, false)) throw Fault.forbidden();
        ledger.settle(ticket, command.input(), command.output(), command.reported(), command.ok(), command.elapsedMs());
    }

    private boolean matches(BillingPort.Reservation ticket, boolean rejected) {
        var r = ticket.request();
        var price = ticket.rate();
        return price != null && ticket.day() != null && ticket.id() != null
                && r.input() >= 0 && r.output() >= 0 && (long) r.input() + r.output() < 100_000_000L
                && price.input() >= 0 && price.output() >= 0 && price.input() <= 10_000_000L
                && price.output() <= 10_000_000L && ticket.reserved() == price.cost(r.input(), r.output())
                && Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from cw_usage where id=? and project=? and run_id is not distinct from ?
                    and model=? and origin=? and reserved_input=? and reserved_output=?
                    and input_rate=? and output_rate=? and (created_at at time zone 'UTC')::date=?
                    and case when ? then basis='NONE' and decision=? else decision in ('ALLOW','DOWNGRADE') end)
                """, Boolean.class, ticket.id(), r.project(), r.runId(), r.model(), r.origin(), r.input(),
                r.output(), price.input(), price.output(), ticket.day(), rejected, ticket.denial()));
    }
}
