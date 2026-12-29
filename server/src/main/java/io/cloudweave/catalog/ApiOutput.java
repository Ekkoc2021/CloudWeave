package io.cloudweave.catalog;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.Actor;
import io.cloudweave.identity.MemberProfile.Channel;

import jakarta.validation.constraints.*;

import java.util.Set;

/** Versioned with the agent. Only the effective view is sent to integration clients. */
public record ApiOutput(
        @NotNull Mode mode,
        @NotNull Delivery reasoning,
        @NotNull Delivery steps,
        @NotNull Delivery answer,
        @Size(max = 128)
                Set<@NotBlank @Pattern(regexp = "[a-z][a-z0-9._-]{0,63}") String>
                        reasoningMembers) {
    public enum Mode {
        AUTO,
        SSE,
        JSON
    }

    public enum Delivery {
        OFF,
        FINAL,
        STREAM
    }

    public static final ApiOutput DEFAULT =
            new ApiOutput(Mode.AUTO, Delivery.STREAM, Delivery.STREAM, Delivery.STREAM, Set.of());

    public ApiOutput {
        reasoningMembers = reasoningMembers == null ? Set.of() : Set.copyOf(reasoningMembers);
    }

    void check() {
        if (answer == Delivery.OFF) throw Fault.invalid("最终回答至少要在结束时返回");
        if (reasoning == Delivery.OFF && !reasoningMembers.isEmpty())
            throw Fault.invalid("关闭模型思考后请清空接收成员");
    }

    public record View(Mode mode, Delivery reasoning, Delivery steps, Delivery answer) {
        public boolean negotiate(Boolean stream) {
            boolean useStream = stream == null ? mode != Mode.JSON : stream;
            if ((mode == Mode.JSON && useStream) || (mode == Mode.SSE && !useStream))
                throw new Fault(406, "OUTPUT_MODE_NOT_ALLOWED", "该 Agent 的调用接口仅支持 " + mode);
            return useStream;
        }

        public boolean stepsEnabled() {
            return steps != Delivery.OFF;
        }

        public boolean reasoningEnabled() {
            return reasoning != Delivery.OFF;
        }
    }

    private Delivery effective(Delivery delivery) {
        return mode == Mode.JSON && delivery == Delivery.STREAM ? Delivery.FINAL : delivery;
    }

    public View forCaller(Actor caller) {
        // A delegated task or bootstrap token cannot inherit a named member's opt-in.
        boolean direct = caller.channel() == Channel.KEY || caller.channel() == Channel.ENTERPRISE;
        boolean allowed = caller.admin() || (direct && reasoningMembers.contains(caller.user()));
        return new View(
                mode,
                allowed ? effective(reasoning) : Delivery.OFF,
                effective(steps),
                effective(answer));
    }
}
