package io.cloudweave.catalog;

import io.cloudweave.common.*;

import jakarta.validation.constraints.*;

import java.util.*;

/** One pinned, non-recursive handoff. The model never supplies identity, arguments or target. */
public record Delegate(
        @NotBlank String agent,
        @NotNull UUID release,
        @NotBlank @Size(min = 4, max = 200) String purpose,
        @NotNull @Size(max = 32) List<@NotBlank String> fields) {
    public static final String TOOL = "delegate_agent";

    public Delegate {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    void check(AgentSpec spec) {
        Json.key(agent);
        if (!spec.inputNames().containsAll(fields) || new HashSet<>(fields).size() != fields.size())
            throw Fault.invalid("子任务只能传递已声明且不重复的业务字段");
    }

    public Map<String, String> project(Map<String, String> input) {
        var result = new LinkedHashMap<String, String>();
        if (input != null)
            for (String name : fields)
                if (input.containsKey(name)) result.put(name, input.get(name));
        return Map.copyOf(result);
    }
}
