package io.cloudweave.evaluation;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.EvalModel.*;

import java.util.List;
import java.util.regex.Pattern;

/** Self-reported provenance. Only the local collector knows the endpoint and its credentials. */
public record ExternalCapture(
        String alias, String revision, String adapter, boolean tokensKnown, boolean costKnown) {
    private static final Pattern LABEL = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");

    void validate(List<Question> questions, List<Trace> traces) {
        if (alias == null
                || !LABEL.matcher(alias).matches()
                || revision == null
                || !LABEL.matcher(revision).matches()
                || !("HTTP_JSON".equals(adapter) || "OPENAI_CHAT".equals(adapter))) {
            throw Fault.invalid("请填写采集器的安全别名、版本及协议，不得填写地址");
        }
        for (int i = 0; i < traces.size(); i++) {
            var t = traces.get(i);
            var q = questions.get(i);
            if (!"completed".equals(t.status())) continue;
            if (t.answer().isBlank()) throw Fault.invalid("外部成功记录缺少回答");
            if ((!q.tools().isEmpty() && t.tools() == null)
                    || (!q.skills().isEmpty() && t.skills() == null)
                    || (!q.memories().isEmpty() && t.memories() == null))
                throw Fault.invalid("题集要求行为证据，外部应用未上报。请另建黑盒题集");
            if ("OPENAI_CHAT".equals(adapter)
                    && (!q.sources().isEmpty()
                            || !q.tools().isEmpty()
                            || !q.skills().isEmpty()
                            || !q.memories().isEmpty()))
                throw Fault.invalid("纯对话仅支持答案评测，内部轨迹请使用结构化接入");
        }
    }
}
