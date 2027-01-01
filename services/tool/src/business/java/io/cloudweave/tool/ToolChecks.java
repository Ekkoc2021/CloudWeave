package io.cloudweave.tool;

import io.cloudweave.common.Fault;

import java.util.ArrayList;
import java.util.List;

/** Only immutable labels and rule codes leave the preview; exception messages may include inputs. */
final class ToolChecks implements ToolInspectionPort.Report {
    private final List<Check> checks = new ArrayList<>();

    void pass(String category, String resource) {
        checks.add(new Check(category, resource, Status.PASS, "OK", "通过"));
    }

    void block(String category, String resource, String code, String reason) {
        checks.add(new Check(category, resource, Status.BLOCK, code, reason));
    }

    void unavailable(String resource, boolean blocks, String code, String reason) {
        checks.add(new Check("TOOL", resource, blocks ? Status.BLOCK : Status.HIDDEN, code, reason));
    }

    void approval(String tool, ApprovalPolicy.Mode mode, boolean joint) {
        String rule = mode == ApprovalPolicy.Mode.DUAL ? "两名独立审批人，至少一名所有者" : "一名独立审批人";
        checks.add(new Check("TOOL", tool, Status.APPROVAL, mode.name(),
                joint ? rule + "。联合授权需所有者复核" : rule));
    }

    void test(String category, String resource, String reason, Runnable validator) {
        try {
            validator.run();
            pass(category, resource);
        } catch (Fault fault) {
            if (fault.status >= 500) throw fault;
            block(category, resource, fault.code, reason);
        }
    }

    boolean denied() {
        return checks.stream().anyMatch(c -> c.status() == Status.BLOCK);
    }

    List<Check> snapshot() {
        return List.copyOf(checks);
    }
}
