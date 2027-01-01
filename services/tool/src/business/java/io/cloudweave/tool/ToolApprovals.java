package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

import static io.cloudweave.tool.Invocation.*;

import io.cloudweave.catalog.*;
import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.production.*;
import io.cloudweave.runtime.Run;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** Admission and approval share input validation, object grants and the project lock. */
@Service
public class ToolApprovals implements ToolApprovalsPort {
    private final InvocationStore store;
    private final InvocationFence fence;
    private final GuardPort guard;
    private final Identities identities;
    private final CatalogPort catalog;
    private final ToolCatalog tools;
    private final RolloutsPort rollouts;
    private final Json json;

    ToolApprovals(
            InvocationStore store,
            InvocationFence fence,
            GuardPort guard,
            Identities identities,
            CatalogPort catalog,
            ToolCatalog tools,
            RolloutsPort rollouts,
            Json json) {
        this.store = store;
        this.fence = fence;
        this.guard = guard;
        this.identities = identities;
        this.catalog = catalog;
        this.tools = tools;
        this.rollouts = rollouts;
        this.json = json;
    }

    Settings settings(Actor a, String key) {
        a.manage();
        identities.fresh(a);
        catalog.draft(a, Json.key(key));
        return current(a, key);
    }

    private Settings current(Actor a, String key) {
        var policy = store.policy(a.project(), key);
        return new Settings(
                policy.revision(),
                policy.ttlSeconds(),
                policy.rules(),
                tools.parameters(a).keySet().stream().sorted().toList());
    }

    @Transactional
    public Settings save(Actor a, String key, Change change) {
        a.own();
        catalog.draft(a, Json.key(key));
        return configure(a, key, change);
    }

    /** Studio calls this after validating an uncommitted draft in the same project. */
    @Transactional
    public Settings configure(Actor a, String key, Change change) {
        a.own();
        identities.fresh(a);
        store.lockProject(a.project());
        var current = current(a, Json.key(key));
        if (current.revision() != change.expectedRevision()) throw Fault.conflict("工具调用策略已变化");
        var names = new HashSet<String>();
        for (var rule : change.rules()) {
            if (!names.add(rule.tool())) throw Fault.invalid("规则中的工具不能重复");
            if (!current.available().contains(rule.tool()) && !current.rules().contains(rule))
                throw Fault.invalid("仅支持已准入的远程工具");
        }
        store.replace(a, key, change);
        return current(a, key);
    }

    private CatalogPort.Published select(Actor a, String key) {
        var release = catalog.availableVersion(a, key, null);
        var route = rollouts.choose(a, key, release.id());
        if (route != null && !route.release().equals(release.id()))
            return catalog.availableVersion(a, key, route.release());
        return release;
    }

    @Transactional
    public Receipt request(Actor a, String key, String idem, Run.Input input) {
        Json.key(key);
        if (!idem.matches("[a-zA-Z0-9._-]{8,128}")) throw Fault.invalid("幂等键应为 8 至 128 个字符");
        store.lockProject(a.project());
        identities.fresh(a);
        var old = store.find(a, key, idem);
        if (old.isPresent()) {
            var ticket = old.get();
            checkInput(ticket, input);
            return ticket.receipt();
        }
        var release = select(a, key);
        var spec = release.spec();
        guard.check(a, input.message(), input.inputs());
        if (input.inputs() != null && !spec.inputNames().containsAll(input.inputs().keySet()))
            throw Fault.invalid("包含应用版本未声明的参数");
        if (spec.studio() != null) {
            var plan = spec.studio();
            plan.validate(input.message(), input.inputs());
            if (!plan.template().isEmpty())
                guard.check(a, plan.render(input.message(), input.inputs()), null);
        }
        tools.validateInputs(a, spec, input.inputs());
        var policy = store.policy(a.project(), key);
        var global = guard.tools(a.project());
        var claims = claims(a, spec, policy, input, global);
        if (claims.isEmpty()) throw Fault.conflict("本次输入无需工具审批");
        int required = claims.stream().anyMatch(c -> policy.mode(c.tool()) == Mode.DUAL) ? 2 : 1;
        return store.insert(
                        a,
                        key,
                        release.id(),
                        idem,
                        input,
                        policy.revision(),
                        claims,
                        required,
                        Math.min(policy.ttlSeconds(), global.approvalSeconds()),
                        global.retentionMinutes())
                .receipt();
    }

    Receipt status(Actor a, UUID id) {
        identities.fresh(a);
        var ticket = store.get(a.project(), id);
        if (!ticket.requestedBy(a)) throw Fault.missing();
        return ticket.receipt();
    }

    List<Receipt> queue(Actor a, boolean history) {
        ToolReviewer.require(a);
        identities.fresh(a);
        return store.list(a, history);
    }

    /** The inbox must use the same queue and object checks as the decision endpoint. */
    public List<UUID> pendingIds(Actor a) {
        return queue(a, false).stream().map(Receipt::id).toList();
    }

    public boolean eligibleForNotice(Actor recipient, UUID id, boolean expired) {
        var ticket = store.get(recipient.project(), id);
        ticket.requireReviewer(recipient);
        if (expired) return ticket.state() == State.EXPIRED;
        if (ticket.state() != State.PENDING
                || ticket.votes().stream()
                        .anyMatch(v -> v.note().reviewer().equals(recipient.user()))) return false;
        return ticket.required() != 2
                || ticket.votes().isEmpty()
                || recipient.role() == MemberProfile.Role.OWNER
                || fence.revalidateVotes(ticket);
    }

    @Transactional
    public Receipt decide(Actor a, UUID id, Decision decision) {
        ToolReviewer.require(a);
        store.lockProject(a.project());
        identities.fresh(a);
        var row = store.get(a.project(), id);
        row.requireReviewer(a);
        if (row.version() != decision.expectedVersion()
                || row.state() != State.PENDING
                || row.votes().stream().anyMatch(v -> v.note().reviewer().equals(a.user())))
            throw Fault.conflict("审批状态已变化或已经复核");
        guard.check(a, decision.reason(), null);
        State next = State.REJECTED;
        if (decision.action() == Action.APPROVE) {
            var requester =
                    identities.resolve(row.project(), row.client(), row.requester(), row.until());
            var release = select(requester, row.agent());
            if (!release.id().equals(row.release())) throw Fault.conflict("应用版本已变化，请重新申请");
            var global = guard.tools(a.project());
            for (var claim : row.claims()) {
                if (global.disabled().contains(claim.tool())) throw Fault.forbidden();
                if (!requester.canCall(claim.tool(), claim.object())) throw Fault.forbidden();
            }
            boolean hasOwner = fence.revalidateVotes(row) || a.role() == MemberProfile.Role.OWNER;
            boolean last = row.votes().size() + 1 == row.required();
            if (last && row.required() == 2 && !hasOwner) throw Fault.forbidden();
            next = last ? State.APPROVED : State.PENDING;
        }
        store.vote(a, row, decision, next);
        return store.get(a.project(), id).receipt();
    }

    private void checkInput(Ticket row, Run.Input input) {
        if (!row.inputHash().equals(fingerprint(json, row.id(), input)))
            throw Fault.conflict("同一审批申请不能改变输入、对象或会话");
    }

    /** Remote checks and binds each run in a Tool transaction with a fresh policy and vote check. */
    @Transactional
    public boolean admission(Actor actor, String key, CatalogPort.Published release,
            Run.Input input, String idem, UUID run) {
        var permit = authorize(actor, key, release, input, idem);
        if (run != null) permit.bind(run);
        return permit != Binding.AUTOMATIC;
    }

    @Transactional
    public void rollback(String project, String client, String user, UUID run) {
        store.rollback(project, client, user, run);
    }

    /** Verify before acquiring a cluster quota slot. Bind in the same admission transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Binding authorize(
            Actor a, String key, CatalogPort.Published release, Run.Input input, String idem) {
        var spec = release.spec();
        if (spec.tools().stream().allMatch(McpDirectory::reserved)) return Binding.AUTOMATIC;
        store.lockProject(a.project());
        var policy = store.policy(a.project(), key);
        var claims = claims(a, spec, policy, input);
        if (claims.isEmpty()) {
            if (policy.revision() != 0 && store.find(a, key, idem).isPresent())
                throw Fault.conflict("已有审批关联此幂等键，请使用新键发起新的请求");
            return Binding.AUTOMATIC;
        }
        if (idem.contains(":"))
            throw new Fault(403, "TOOL_APPROVAL_UNSUPPORTED", "受审批保护的工具须由申请人直接发起运行");
        var ticket =
                store.find(a, key, idem)
                        .orElseThrow(() -> new Fault(409, "TOOL_APPROVAL_REQUIRED", "请先申请工具调用审批"));
        checkInput(ticket, input);
        if (!ticket.release().equals(release.id())
                || ticket.revision() != policy.revision()
                || !ticket.claims().equals(claims)) throw Fault.conflict("审批绑定已变化，请重新申请");
        if (ticket.state() != State.APPROVED)
            throw new Fault(409, "TOOL_APPROVAL_" + ticket.state(), "审批尚未通过或已失效");
        fence.requireQuorum(ticket);
        return run -> store.bind(a, ticket, run);
    }

    /**
     * A batch cannot vote on behalf of its submitter. Check the whole batch before
     * reserving a job, including optional tools only bound by a later question.
     * Never issue a ticket here. Each live run still checks the current policy.
     */
    public void requireUnattended(
            Actor actor, String key, AgentSpec spec, List<Map<String, String>> samples) {
        if (spec.tools().stream().allMatch(McpDirectory::reserved)) return;
        var policy = store.policy(actor.project(), key);
        if (spec.tools().stream().allMatch(name -> policy.mode(name) == Mode.AUTO)) return;
        var global = guard.tools(actor.project());
        var targets = tools.validate(actor, spec);
        for (int i = 0; i < samples.size(); i++) {
            if (!claims(actor, spec, policy, samples.get(i), global, targets).isEmpty())
                throw new Fault(
                        403,
                        "TOOL_APPROVAL_UNSUPPORTED",
                        "第 " + (i + 1) + " 题需本人发起工具审批，不能批量代办。请走独立审批后脱敏回放。");
        }
    }

    // Pure computation shared with the owner's read-only preview. Neither issues nor consumes a
    // ticket.
    private List<Claim> claims(Actor a, AgentSpec spec, Policy policy, Run.Input input) {
        if (spec.tools().stream().allMatch(name -> policy.mode(name) == Mode.AUTO))
            return List.of();
        return claims(a, spec, policy, input, guard.tools(a.project()));
    }

    List<Claim> claims(Actor a, AgentSpec spec, Policy policy, Run.Input input, GuardPort.ToolLimits global) {
        if (spec.tools().stream().allMatch(name -> policy.mode(name) == Mode.AUTO))
            return List.of();
        return claims(a, spec, policy, input.inputs(), global, tools.validate(a, spec));
    }

    private List<Claim> claims(
            Actor a, AgentSpec spec, Policy policy, Map<String, String> inputs,
            GuardPort.ToolLimits global, List<McpContracts.Target> targets) {
        var result = new ArrayList<Claim>();
        for (var target : targets) {
            var b = target.binding();
            var mode = policy.mode(b.name());
            if (mode == Mode.AUTO) continue;
            if (mode == Mode.DENY) throw new Fault(403, "TOOL_DENIED", "应用绑定了禁用的工具");
            String value = inputs == null ? null : inputs.get(b.parameter());
            if (!Rights.validValue(value) || !a.canCall(b.name(), value)) {
                if (spec.requiredTools().contains(b.name())) throw Fault.forbidden();
                continue;
            }
            if (global.disabled().contains(b.name())) throw Fault.forbidden();
            var args =
                    target.schema() == null
                            ? json.mapper().createObjectNode().put(b.parameter(), value)
                            : ContractSchema.arguments(target.schema(), inputs, true);
            if (!JointAccess.allows(a, b.name(), target.contract(), args)) throw Fault.forbidden();
            result.add(Claim.of(json, target, args));
        }
        result.sort(Comparator.comparing(Claim::tool));
        return result;
    }
}
