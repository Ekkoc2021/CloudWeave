package io.cloudweave.tool;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.catalog.ApiOutput;
import io.cloudweave.catalog.Catalog;
import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.context.MemoryPlans;
import io.cloudweave.identity.*;
import io.cloudweave.knowledge.RetrievalPlans;
import io.cloudweave.production.Guard;
import io.cloudweave.production.GuardPolicy;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * A repeatable-read view of a saved draft, member and current project policy.
 * Evaluates only admission rules that precede a new conversation. No token, approval,
 * reservation, guard audit, model call, tool execution or retrieval is produced.
 */
@RestController
@RequestMapping("/admin")
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class AccessPreviewApi {
    record Sample(
            @NotBlank @Size(max = 64) String member,
            @Positive long expectedMemberVersion,
            @Positive long expectedRevision,
            @NotBlank @Size(max = 16000) String message,
            @Size(max = 32) Map<@Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{0,47}") String,
                    @NotNull @Size(max = 512) String> inputs) {
        @Override
        public String toString() {
            return "Sample[redacted]";
        }
    }

    record Result(
            String verdict,
            long revision,
            PreviewMembers.Subject subject,
            long guardRevision,
            long policyRevision,
            int reviewers,
            boolean ownerRequired,
            int approvalSeconds,
            ApiOutput.View apiOutput,
            List<PreviewChecks.Check> checks) {}

    private final PreviewMembers members;
    private final Catalog catalog;
    private final RetrievalPlans retrieval;
    private final MemoryPlans memory;
    private final Guard guard;
    private final ToolInspection inspection;

    AccessPreviewApi(
            PreviewMembers members,
            Catalog catalog,
            RetrievalPlans retrieval,
            MemoryPlans memory,
            Guard guard,
            ToolInspection inspection) {
        this.members = members;
        this.catalog = catalog;
        this.retrieval = retrieval;
        this.memory = memory;
        this.guard = guard;
        this.inspection = inspection;
    }

    @GetMapping("/quality/subjects")
    public List<PreviewMembers.Subject> subjects(@Caller Actor owner) {
        return members.list(owner);
    }

    @PostMapping("/agents/{key}/access-preview")
    public Result preview(
            @Caller Actor owner, @PathVariable String key, @Valid @RequestBody Sample request) {
        var member = members.resolve(owner, request.member(), request.expectedMemberVersion());
        var draft = catalog.draft(owner, Json.key(key));
        if (draft.revision() != request.expectedRevision())
            throw Fault.conflict("应用草稿已变更，请刷新后重新预演");
        var actor = member.actor();
        var spec = draft.spec();
        var global = guard.current(owner.project());
        var input = new Run.Input(request.message(), null,
                request.inputs() == null ? Map.of() : request.inputs());
        var checks = new PreviewChecks();
        checks.credential(member.subject().credential());
        checks.require("AGENT", key, actor.canUse(key), "缺少应用使用权限");
        checks.test("INPUT", key, "核对参数、消息模板和项目输入限制",
                () -> validateInput(spec, input, global.config()));
        if (spec.grounded()) {
            checks.require("KNOWLEDGE", spec.knowledgeBase(), actor.canRead(spec.knowledgeBase()),
                    "请授权主知识库中的业务文档");
            checks.test("RETRIEVAL", key, "核对多库范围与检索版本",
                    () -> retrieval.verify(actor, spec));
        }
        if (spec.memoryRef() != null) {
            checks.test("MEMORY", spec.memoryRef(), "核对记忆模板版本及历史窗口",
                    () -> memory.resolve(actor, spec));
        }
        if (spec.delegate() != null) {
            checks.test("DELEGATE", spec.delegate().agent(), "核对子应用权限、锁定版本和参数",
                    () -> validateChild(actor, key, spec, input, global.config()));
        }
        var review = inspection.evaluate(actor, key, spec, input, global.config(), checks);
        String verdict = checks.denied() ? "DENY" : review.count() > 0 ? "REVIEW" : "ALLOW";
        return new Result(verdict, draft.revision(), member.subject(), global.revision(),
                review.revision(), review.count(), review.ownerRequired(), review.seconds(),
                spec.outputPolicy().forCaller(actor), checks.snapshot());
    }

    private void validateChild(
            Actor actor, String key, AgentSpec spec, Run.Input input, GuardPolicy policy) {
        catalog.validateDelegate(actor, key, spec);
        var delegate = spec.delegate();
        var child = catalog.availableVersion(actor, delegate.agent(), delegate.release()).spec();
        var projected = new Run.Input(
                input.message(), null, delegate.project(input.inputs()));
        validateInput(child, projected, policy);
        inspection.validateChild(actor, delegate.agent(), child, projected);
    }

    static void validateInput(AgentSpec spec, Run.Input sample, GuardPolicy policy) {
        policy.signal(sample.message());
        sample.inputs().values().forEach(policy::signal);
        if (!spec.inputNames().containsAll(sample.inputs().keySet()))
            throw Fault.invalid("包含未声明的参数");
        if (spec.studio() != null) {
            spec.studio().validate(sample.message(), sample.inputs());
            if (!spec.studio().template().isEmpty())
                policy.signal(spec.studio().render(sample.message(), sample.inputs()));
        }
    }
}
