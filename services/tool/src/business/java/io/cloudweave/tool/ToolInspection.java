package io.cloudweave.tool;

import io.cloudweave.tool.ApprovalPolicy.*;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.ContractSchema;
import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.Rights;
import io.cloudweave.production.GuardPolicy;
import io.cloudweave.production.GuardPort;
import io.cloudweave.runtime.Run;
import io.cloudweave.tool.Invocation.*;

import org.springframework.stereotype.Component;

import java.util.Map;

/** Explanations supplement, but never replace, the production validators and approval selection. */
@Component
record ToolInspection(ToolCatalog tools, InvocationStore store, ToolApprovals approvals, GuardPort guard)
        implements ToolInspectionPort {
    private GuardPort.ToolLimits limits(Actor actor, long revision) {
        var limits = guard.tools(actor.project());
        if (limits.revision() != revision) throw Fault.conflict("项目安全策略已变化，请重新预演");
        return limits;
    }

    @Override
    public Review evaluate(Actor actor, String key, AgentSpec spec, Run.Input input, long guardRevision) {
        var global = limits(actor, guardRevision);
        var checks = new ToolChecks();
        var policy = store.policy(actor.project(), key);
        checks.test("RESOURCES", key, "检查 Skill、工具登记、沙盒和项目禁用规则",
                () -> tools.verify(actor, key, spec, global));
        if (!spec.usesTools()) return new Review(policy.revision(), 0, false, 0, checks.snapshot());
        try {
            for (String name : spec.tools()) {
                if (name.equals("current_date") || GuardPolicy.BOX_NAMES.contains(name)) {
                    boolean permitted = actor.canCall(name, name.equals("current_date") ? null : key);
                    if (!permitted || global.disabled().contains(name))
                        checks.unavailable(name, spec.requiredTools().contains(name),
                                "TOOL_UNAVAILABLE", "检查工具授权和项目启用状态");
                    else checks.pass("TOOL", name);
                }
            }
            for (var target : tools.validate(actor, spec))
                explain(actor, target, spec.requiredTools().contains(target.binding().name()),
                        input.inputs(), policy.mode(target.binding().name()), global, checks);

            tools.validateInputs(actor, spec, input.inputs());
            var claims = approvals.claims(actor, spec, policy, input, global);
            if (!claims.isEmpty()) {
                boolean dual = claims.stream().anyMatch(c -> policy.mode(c.tool()) == Mode.DUAL);
                for (var claim : claims)
                    checks.approval(claim.tool(), policy.mode(claim.tool()), claim.joint());
                return new Review(policy.revision(), dual ? 2 : 1,
                        dual || claims.stream().anyMatch(Claim::joint),
                        Math.min(policy.ttlSeconds(), global.approvalSeconds()), checks.snapshot());
            }
        } catch (Fault fault) {
            if (fault.status >= 500) throw fault;
            checks.block("ADMISSION", key, fault.code, "运行时工具校验或调用策略拒绝提交");
        }
        return new Review(policy.revision(), 0, false, 0, checks.snapshot());
    }

    @Override
    public void validateChild(Actor actor, String key, AgentSpec child, Run.Input projected, long guardRevision) {
        tools.validateInputs(actor, child, projected.inputs());
        if (child.usesTools() && !approvals.claims(
                actor, child, store.policy(actor.project(), key), projected, limits(actor, guardRevision)).isEmpty())
            throw new Fault(403, "TOOL_APPROVAL_UNSUPPORTED", "子任务不可代替申请人审批");
    }

    static void explain(
            Actor actor, McpContracts.Target target, boolean required, Map<String, String> inputs,
            Mode mode, GuardPort.ToolLimits global, ToolChecks checks) {
        var binding = target.binding();
        String name = binding.name();
        String field = binding.parameter();
        String value = inputs.get(field);
        if (mode == Mode.DENY) {
            checks.block("TOOL", name, "TOOL_DENIED", "应用调用策略禁止该工具");
            return;
        }
        if (!Rights.validValue(value) || !actor.canCall(name, value)) {
            boolean valid = Rights.validValue(value);
            checks.unavailable(name + " · " + field, required,
                    valid ? "OBJECT_DENIED" : "OBJECT_INPUT",
                    valid ? "缺少该业务对象的精确授权" : "缺少合法的业务对象标识");
            return;
        }
        boolean blocks = required || mode != Mode.AUTO;
        if (global.disabled().contains(name)) {
            checks.unavailable(name, blocks, "PROJECT_DENIED", "项目安全策略禁止该工具");
            return;
        }
        checks.pass("OBJECT", name + " · " + field);
        if (target.schema() == null) return;
        try {
            var args = ContractSchema.arguments(target.schema(), inputs, true);
            JointAccess.dimensions(actor, name, target.contract(), args).forEach((path, allowed) -> {
                String label = name + " · " + path;
                if (allowed) checks.pass("JOINT", label);
                else checks.unavailable(label, blocks, "JOINT_DENIED", "该维度要求每个对象都具有授权");
            });
        } catch (Fault fault) {
            if (fault.status >= 500) throw fault;
            checks.unavailable(name, blocks, fault.code, "参数不符合已登记的工具契约");
        }
    }
}
