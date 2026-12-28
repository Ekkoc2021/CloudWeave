package io.cloudweave.skill;

import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.common.*;

import jakarta.validation.constraints.*;

import java.util.*;

/** An application can only narrow its own tool set by attaching a skill. */
public record SkillProfile(
        @NotBlank @Size(max = 80) String name,
        @NotBlank @Size(max = 240) String summary,
        @NotBlank @Size(max = 4000) String instructions,
        @NotNull Loading loading,
        @NotNull Boolean search,
        @NotNull @Size(max = 256) List<@NotBlank String> agents,
        @NotNull @Size(max = 32) List<@NotBlank String> tools) {
    public enum Loading {
        INLINE,
        ON_DEMAND
    }

    public SkillProfile {
        agents = agents == null ? null : List.copyOf(agents);
        tools = tools == null ? null : List.copyOf(tools);
    }

    public void check() {
        agents.forEach(Json::key);
        tools.forEach(Json::key);
        if (new HashSet<>(agents).size() != agents.size()
                || new HashSet<>(tools).size() != tools.size())
            throw Fault.invalid("技能中的应用与工具不得重复");
        if ((search || loading == Loading.ON_DEMAND) && tools.isEmpty())
            throw Fault.invalid("按需加载或搜索需要可用的工具清单");
    }

    public void validate(String key, AgentSpec spec) {
        if (!agents.isEmpty() && !agents.contains(key)) throw Fault.forbidden();
        if (!spec.tools().containsAll(tools) || !tools.containsAll(spec.requiredTools()))
            throw Fault.invalid("技能工具须在应用清单内，且必须保留所有必调工具");
        int overhead =
                (loading == Loading.ON_DEMAND ? 1 : 0)
                        + ((search
                                        || spec.discovery() != null
                                                && spec.discovery().tools()
                                                        != io.cloudweave.catalog.DiscoveryPlan.Match
                                                                .KEYWORD)
                                ? 1
                                : 0);
        if (overhead + Math.max(tools.isEmpty() ? 0 : 1, spec.requiredTools().size())
                > spec.limits().toolCalls()) throw Fault.invalid("调用预算不足以加载技能、搜索并执行目标工具");
    }

    public String prompt() {
        return (loading == Loading.INLINE
                        ? "\n遵循已发布操作规范。\n" + instructions
                        : "\n技能摘要：" + summary + "。需要工具时先调用 load_skill 获取操作步骤。")
                + (search ? "\n使用 search_tools 按关键词查找允许的工具后再调用。" : "");
    }
}
