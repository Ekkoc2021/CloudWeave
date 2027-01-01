package io.cloudweave.runtime;

import io.cloudweave.common.Fault;
import io.cloudweave.governance.UsageData;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Local in the legacy assembly, behind Runs.Capture in the domain deployment. */
@Component
record RuntimeEvidence(RunStore store, JdbcTemplate db, Json json, UsageData usage) implements AssessmentEvidence {
    // Confirm the exact assessment locally before requesting its scoped billing aggregate.
    // Tool arguments, model output, prompt, thinking and document text never leave the event table.
    private static final String CAPTURE = """
            select greatest(0,round(extract(epoch from r.finished_at-r.created_at)*1000))::bigint as latency,
                   signals.tools, signals.skills, signals.sources
            from cw_run r
            cross join lateral (
                select coalesce(jsonb_agg(data->>'name' order by seq)
                                filter(where kind='studio.tool'),'[]') as tools,
                       coalesce(jsonb_agg(data->'skills' order by seq)
                                filter(where kind='studio.prepare'),'[]') as skills,
                       coalesce(jsonb_agg(data->'ids' order by seq)
                                filter(where kind='studio.evidence'),'[]') as sources
                from cw_event where not ? and run_id=r.id
                    and kind in ('studio.prepare','studio.tool','studio.evidence')
            ) signals
            where r.id=? and r.project=? and r.client=? and r.actor=? and r.idem_key=?
              and r.assessment and r.forgotten_at is null and r.status not in ('queued','running')
            """;

    @Override
    public Summary capture(Actor actor, UUID job, int position, UUID run, boolean judge) {
        actor.manage();
        if (actor.channel() == MemberProfile.Channel.DELEGATED) throw Fault.forbidden();
        if (job == null || run == null || position < 0) throw Fault.invalid("无效的评测任务");
        // Recheck user, active release, grants, source visibility and revocation on every call.
        if (!store.require(actor, run).terminal()) throw Fault.conflict("评测运行尚未结束");
        String key = (judge ? "ej:" : "ev:") + job + ":" + position;
        var signals = db.query(CAPTURE,
                        (row, n) -> new Summary(
                                List.of(json.read(row.getString("tools"), String[].class)),
                                flatten(json.read(row.getString("skills"), String[][].class)),
                                flatten(json.read(row.getString("sources"), UUID[][].class)),
                                row.getLong("latency"), 0L, 0L),
                        judge, run, actor.project(), actor.client(), actor.user(), key)
                .stream().findFirst().orElseThrow(Fault::missing);
        var bill = usage.totals(new UsageData.Batch(actor.project(), java.util.Set.of(run)))
                .bills().getOrDefault(run, UsageData.Bill.EMPTY);
        return new Summary(signals.tools(), signals.skills(), signals.sources(), signals.latencyMs(),
                bill.tokens(), bill.cost());
    }

    private static <T> List<T> flatten(T[][] events) {
        return Arrays.stream(events).flatMap(Arrays::stream).toList();
    }
}
