package io.cloudweave.evaluation;

import io.cloudweave.common.*;
import io.cloudweave.evaluation.BlindScoring.*;
import io.cloudweave.identity.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Service
class BlindReview {
    record Reader(String user, String client) {}

    record Start(UUID jobId, List<Reader> readers, Policy policy, boolean consent) {}

    record Ballot(List<Mark> marks) {}

    record Entry(UUID id, String role, String state, boolean submitted, Instant createdAt) {}

    record Item(UUID ticket, String question, String answer) {}

    record View(
            UUID id, String state, Policy policy, List<Item> items, Report report, UUID source) {}

    private record Campaign(
            UUID id, UUID job, String owner, String client, String state, Policy policy) {
        boolean owns(Actor a) {
            return owner.equals(a.user()) && client.equals(a.client());
        }
    }

    private record Seat(int slot, List<Ticket> tickets, List<Mark> marks) {
        boolean available(Campaign row) {
            return marks == null
                    && !tickets.isEmpty()
                    && row.state.equals(slot == 2 ? "ARBITRATION" : "OPEN");
        }

        Map<String, Integer> votes() {
            return marks == null ? Map.of() : BlindScoring.decode(tickets, marks);
        }
    }

    private static final List<String> ROLES = List.of("READER", "READER", "ARBITER");
    private final JdbcTemplate db;
    private final Json json;
    private final Audit audit;
    private final Identities identities;
    private final EvalStore store;
    private final EvaluationService service;

    BlindReview(
            JdbcTemplate db,
            Json json,
            Audit audit,
            Identities identities,
            EvalStore store,
            EvaluationService service) {
        this.db = db;
        this.json = json;
        this.audit = audit;
        this.identities = identities;
        this.store = store;
        this.service = service;
    }

    @Transactional
    public UUID create(Actor a, Start req) {
        service.check(a);
        if (!req.consent
                || req.jobId == null
                || req.readers == null
                || req.readers.size() != 3
                || req.policy == null) throw Fault.invalid("须确认分享脱敏问答，并指定两位评审及一位仲裁人");
        req.policy.checked();
        Set<String> seen = new HashSet<>(Set.of(a.user()));
        for (var reader : req.readers) {
            if (reader == null
                    || reader.user == null
                    || !seen.add(reader.user)
                    || reader.client == null
                    || reader.client.startsWith("d.")
                    || (reader.client.startsWith("m.")
                            && !reader.client.matches(
                                    "m\\.[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
                throw Fault.invalid("请填写项目内不同人员的当前授权标识");
            identities
                    .resolve(a.project(), reader.client, reader.user, Instant.now().plusSeconds(60))
                    .manage();
        }
        var job = store.job(a, req.jobId, true);
        if (job.live() || !job.complete() || job.total() > 50)
            throw Fault.invalid("请选取已脱敏并完成的回放批次，最多 50 题");
        var samples = store.samples(job.id());
        if (samples.size() != job.total()
                || samples.stream()
                        .anyMatch(
                                s ->
                                        !"completed".equals(s.trace().status())
                                                || s.trace().answer() == null
                                                || s.trace().answer().isBlank()))
            throw Fault.invalid("盲标题目必须都有完成的回答");
        var questions = samples.stream().map(s -> s.trace().id()).toList();
        UUID id = UUID.randomUUID();
        if (db.update(
                        """
                        insert into cw_eval_blind(id,project,client,actor,job_id,policy,state)
                        values(?,?,?,?,?,?::jsonb,'OPEN') on conflict do nothing
                        """,
                        id,
                        a.project(),
                        a.client(),
                        a.user(),
                        job.id(),
                        json.write(req.policy))
                != 1) throw Fault.conflict("该回放已有未撤销的盲标");
        for (int i = 0; i < 3; i++) {
            var reader = req.readers.get(i);
            db.update(
                    """
                    insert into cw_eval_ballot(campaign,project,client,actor,slot,tickets)
                    values(?,?,?,?,?,?::jsonb)
                    """,
                    id,
                    a.project(),
                    reader.client,
                    reader.user,
                    i,
                    i == 2 ? "[]" : json.write(BlindScoring.shuffle(questions)));
        }
        audit.record(a, "evaluation.blind.create", id.toString());
        return id;
    }

    List<Entry> list(Actor a, int offset) {
        service.check(a);
        if (offset < 0) throw Fault.invalid("无效偏移量");
        return db.query(
                """
select c.id,c.state,c.created_at,b.slot,b.submitted_at
from cw_eval_blind c left join cw_eval_ballot b on b.campaign=c.id and b.client=? and b.actor=?
where c.project=? and ((c.client=? and c.actor=?) or
    (b.slot is not null and (b.slot<>2 or b.tickets<>'[]'::jsonb)))
order by c.created_at desc,c.id desc limit 50 offset ?
""",
                (r, n) ->
                        new Entry(
                                r.getObject("id", UUID.class),
                                r.getObject("slot") == null ? "OWNER" : ROLES.get(r.getInt("slot")),
                                r.getString("state"),
                                r.getTimestamp("submitted_at") != null,
                                r.getTimestamp("created_at").toInstant()),
                a.client(),
                a.user(),
                a.project(),
                a.client(),
                a.user(),
                offset);
    }

    private Campaign lock(Actor a, UUID id) {
        service.check(a);
        return db
                .query(
                        """
                        select * from cw_eval_blind where id=? and project=? and
                        ((client=? and actor=?) or exists(select 1 from cw_eval_ballot b
                        where b.campaign=? and b.client=? and b.actor=?)) for update
                        """,
                        (r, n) ->
                                new Campaign(
                                        id,
                                        r.getObject("job_id", UUID.class),
                                        r.getString("actor"),
                                        r.getString("client"),
                                        r.getString("state"),
                                        json.read(r.getString("policy"), Policy.class)),
                        id,
                        a.project(),
                        a.client(),
                        a.user(),
                        id,
                        a.client(),
                        a.user())
                .stream()
                .findFirst()
                .orElseThrow(Fault::missing);
    }

    private List<Seat> seats(UUID id) {
        return db.query(
                "select slot,tickets,scores from cw_eval_ballot where campaign=? order by slot",
                (r, n) ->
                        new Seat(
                                r.getInt(1),
                                List.of(json.read(r.getString(2), Ticket[].class)),
                                r.getString(3) == null
                                        ? null
                                        : List.of(json.read(r.getString(3), Mark[].class))),
                id);
    }

    private Seat mine(Actor a, UUID id) {
        int slot =
                db
                        .query(
                                "select slot from cw_eval_ballot where campaign=? and client=? and"
                                        + " actor=?",
                                (r, n) -> r.getInt(1),
                                id,
                                a.client(),
                                a.user())
                        .stream()
                        .findFirst()
                        .orElseThrow(Fault::missing);
        return seats(id).get(slot);
    }

    @Transactional
    public View view(Actor a, UUID id) {
        var c = lock(a, id);
        if (c.owns(a)) {
            Report report = null;
            if (c.state.equals("CLOSED")) {
                var s = seats(id);
                report =
                        BlindScoring.summarize(
                                c.policy, s.get(0).votes(), s.get(1).votes(), s.get(2).votes());
            }
            return new View(id, c.state, c.policy, List.of(), report, c.job);
        }
        var seat = mine(a, id);
        if (!seat.available(c)) throw Fault.missing();
        // A revoked creator grant cannot keep sharing a previously visible replay.
        identities.resolve(a.project(), c.client, c.owner, Instant.now().plusSeconds(60)).manage();
        // Deliberately project just the shared text. Never serialize a Suite, Trace or report to a
        // rater.
        var items =
                db.query(
                        """
select (t->>'ticket')::uuid, q->>'message', s.payload->'trace'->>'answer'
from cw_eval_ballot b join cw_eval_blind c on c.id=b.campaign
join cw_eval_job j on c.job_id=j.id join cw_eval_suite v on j.suite_id=v.id
cross join lateral jsonb_array_elements(b.tickets) with ordinality as deck(t,ord)
join cw_eval_sample s on s.job_id=j.id and s.question_id=t->>'question'
cross join lateral jsonb_array_elements(v.questions) q
where b.campaign=? and b.slot=? and q->>'id'=t->>'question' order by ord
""",
                        (r, n) ->
                                new Item(
                                        r.getObject(1, UUID.class), r.getString(2), r.getString(3)),
                        id,
                        seat.slot);
        if (items.size() != seat.tickets.size()) throw Fault.conflict("盲标题目不完整");
        audit.record(a, "evaluation.blind.read", id.toString());
        return new View(id, c.state, c.policy, items, null, null);
    }

    @Transactional
    public void cancel(Actor a, UUID id) {
        var c = lock(a, id);
        if (!c.owns(a)) throw Fault.missing();
        if (!Set.of("OPEN", "ARBITRATION").contains(c.state)) throw Fault.conflict("盲标已经结束");
        db.update("update cw_eval_blind set state='CANCELLED' where id=?", id);
        audit.record(a, "evaluation.blind.cancel", id.toString());
    }

    @Transactional
    public void vote(Actor a, UUID id, Ballot ballot) {
        var c = lock(a, id);
        var seat = mine(a, id);
        if (!seat.available(c)) throw Fault.conflict("尚未分配或已锁票");
        BlindScoring.decode(seat.tickets, ballot.marks);
        db.update(
                "update cw_eval_ballot set scores=?::jsonb,submitted_at=clock_timestamp() where"
                        + " campaign=? and slot=?",
                json.write(ballot.marks),
                id,
                seat.slot);
        var s = seats(id);
        if (s.get(0).marks != null && s.get(1).marks != null) {
            var ids = BlindScoring.disputed(c.policy, s.get(0).votes(), s.get(1).votes());
            boolean arbitrate = seat.slot != 2 && !ids.isEmpty();
            if (arbitrate)
                db.update(
                        "update cw_eval_ballot set tickets=?::jsonb where campaign=? and slot=2",
                        json.write(BlindScoring.shuffle(ids)),
                        id);
            db.update(
                    "update cw_eval_blind set state=? where id=?",
                    arbitrate ? "ARBITRATION" : "CLOSED",
                    id);
        }
        audit.record(a, "evaluation.blind.vote", id.toString());
    }
}
