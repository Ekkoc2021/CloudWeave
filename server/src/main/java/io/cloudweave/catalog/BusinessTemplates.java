package io.cloudweave.catalog;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.registry.Registry;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** Immutable project-local recipes. Applying one can only create an unpublished draft. */
@Service
public class BusinessTemplates {
    enum Preset {
        FIBER,
        POLICY,
        HANDOVER
    }

    record Capture(
            @PositiveOrZero long expectedRevision,
            @NotNull Boolean enabled,
            @NotBlank String source,
            @NotNull UUID release) {}

    record Recipe(String source, UUID release, AgentSpec spec) {}

    record Use(
            Preset preset,
            @Size(max = 86) String ref,
            @NotBlank String target,
            @NotBlank @Size(max = 80) String name,
            @NotBlank @Size(max = 48) String line,
            String knowledgeBase) {}

    private final Catalog catalog;
    private final Registry registry;
    private final Identities identities;
    private final Audit audit;

    BusinessTemplates(Catalog catalog, Registry registry, Identities identities, Audit audit) {
        this.catalog = catalog;
        this.registry = registry;
        this.identities = identities;
        this.audit = audit;
    }

    @Transactional
    public Registry.Item<Recipe> capture(Actor a, String key, Capture c) {
        a.manage();
        identities.fresh(a);
        if (!c.enabled) {
            var prior =
                    registry.resolve(
                            a,
                            Registry.Kind.TEMPLATE,
                            key + "@" + c.expectedRevision,
                            Recipe.class);
            return registry.save(
                    a,
                    Registry.Kind.TEMPLATE,
                    key,
                    new Registry.Change<>(c.expectedRevision, false, prior),
                    Recipe.class);
        }
        var release = catalog.version(a, Json.key(c.source), null);
        if (!release.id().equals(c.release)) throw Fault.conflict("来源版本已变化");
        var recipe = new Recipe(c.source, c.release, release.spec());
        return registry.save(
                a,
                Registry.Kind.TEMPLATE,
                key,
                new Registry.Change<>(c.expectedRevision, c.enabled, recipe),
                Recipe.class);
    }

    static AgentSpec builtin(Use form) {
        var type = form.preset;
        String prompt =
                switch (type) {
                    case FIBER -> "依据授权规范排查专线告警。区分已知现象、待确认项和建议步骤，引用资料，不得声称已派单。";
                    case POLICY -> "依据已授权的资费与适用条件作答，标明来源和例外情况。证据不足时明确说明。";
                    case HANDOVER -> "按现象、证据、已做操作和下一步整理值班交接。不要猜测缺失信息或声称已执行操作。";
                };
        boolean rag = type != Preset.HANDOVER;
        if (!rag && form.knowledgeBase != null) throw Fault.invalid("交接模板不使用知识库");
        return new AgentSpec(
                form.name,
                "业务线 " + form.line,
                "服务范围为" + form.line + "。" + prompt,
                rag ? AgentSpec.Mode.RAG : AgentSpec.Mode.CHAT,
                rag ? Json.key(form.knowledgeBase) : null,
                3,
                rag ? 0 : 3,
                60,
                List.of(),
                "",
                type == Preset.FIBER ? List.of("workOrderId") : List.of());
    }

    @Transactional
    public Catalog.Draft create(Actor a, Use form) {
        a.manage();
        identities.fresh(a);
        if ((form.preset == null) == (form.ref == null)) throw Fault.invalid("请选择一个模板来源");
        if (!form.line.matches("[\\p{L}\\p{N}._ -]{1,48}")) throw Fault.invalid("业务线仅支持名称或标识");
        AgentSpec spec;
        if (form.preset != null) spec = builtin(form);
        else {
            if (form.knowledgeBase != null) throw Fault.invalid("项目模板保留原知识库，请在草稿内编辑");
            var s = registry.resolve(a, Registry.Kind.TEMPLATE, form.ref, Recipe.class).spec();
            if (s.instructions().length() + form.line.length() + 7 > 8000)
                throw Fault.invalid("模板指令过长，请缩短后重试");
            spec =
                    new AgentSpec(
                            form.name,
                            s.description(),
                            "服务范围为" + form.line + "。\n" + s.instructions(),
                            s.mode(),
                            s.knowledgeBase(),
                            s.topK(),
                            s.historyTurns(),
                            s.timeoutSeconds(),
                            s.tools(),
                            s.skill(),
                            s.inputNames(),
                            s.modelRef(),
                            s.requiredTools(),
                            s.policyRef(),
                            s.limits(),
                            s.skillRef(),
                            s.retrievalRef(),
                            s.memoryRef(),
                            s.studio(),
                            s.apiOutput());
        }
        var draft = catalog.save(a, form.target, 0, spec);
        audit.record(
                a,
                "template.applied",
                Objects.toString(form.ref, String.valueOf(form.preset)) + "/" + form.target);
        return draft;
    }
}

@RestController
@RequestMapping("/admin/templates")
record TemplateApi(BusinessTemplates templates, Registry registry) {
    @GetMapping
    List<Registry.Item<BusinessTemplates.Recipe>> list(@Caller Actor a) {
        return registry.list(a, Registry.Kind.TEMPLATE, BusinessTemplates.Recipe.class);
    }

    @PutMapping("/{key}")
    Registry.Item<BusinessTemplates.Recipe> capture(
            @Caller Actor a,
            @PathVariable String key,
            @RequestBody @Valid BusinessTemplates.Capture form) {
        return templates.capture(a, key, form);
    }

    @PostMapping("/apply")
    Catalog.Draft create(@Caller Actor a, @RequestBody @Valid BusinessTemplates.Use form) {
        return templates.create(a, form);
    }
}
