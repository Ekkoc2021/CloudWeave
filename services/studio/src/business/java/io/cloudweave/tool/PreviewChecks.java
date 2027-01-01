package io.cloudweave.tool;

import io.cloudweave.common.Fault;
import io.cloudweave.identity.PreviewMembers;

import java.util.ArrayList;
import java.util.List;

/** Only immutable labels and rule codes leave the preview; exception messages may include inputs. */
final class PreviewChecks implements ToolInspectionPort.Report {
    private final List<Check> checks = new ArrayList<>();

    void credential(PreviewMembers.CredentialState state) {
        switch (state) {
            case KEY_ACTIVE -> pass("MEMBER", "成员凭据");
            case IDP_REQUIRED -> checks.add(new Check("MEMBER", "企业身份", Status.NOTICE,
                    state.name(), "仅按成员映射预演，调用时仍需有效企业令牌"));
            case DISABLED -> block("MEMBER", "成员状态", state.name(), "该成员已停用");
            case NO_KEY -> block("MEMBER", "成员凭据", state.name(), "尚未签发密钥或已撤销");
            case EXPIRED -> block("MEMBER", "成员凭据", state.name(), "密钥已过期");
        }
    }

    void require(String category, String resource, boolean allowed, String missing) {
        if (allowed) pass(category, resource);
        else block(category, resource, "ACCESS_DENIED", missing);
    }

    void pass(String category, String resource) {
        checks.add(new Check(category, resource, Status.PASS, "OK", "通过"));
    }

    void block(String category, String resource, String code, String reason) {
        checks.add(new Check(category, resource, Status.BLOCK, code, reason));
    }

    void addAll(List<Check> report) {
        checks.addAll(report);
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
