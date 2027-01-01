package io.cloudweave.governance;

import io.cloudweave.common.Fault;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Each owner compares all eligible buckets against detail in one local snapshot. */
@Component
final class WindowAudit {
    record Result(Instant measuredAt, long requestDifferences, long tokenDifferences) {
        boolean consistent() {
            return requestDifferences == 0 && tokenDifferences == 0;
        }
    }

    interface Requests {
        long differences(String project);
    }

    private final Requests requests;
    private final UsageData usage;

    WindowAudit(Requests requests, UsageData usage) {
        this.requests = requests;
        this.usage = usage;
    }

    Result inspect(String project) {
        return new Result(Instant.now(), requests.differences(project), usage.differences(project));
    }

    void requireConsistent(String project) {
        if (!inspect(project).consistent())
            throw new Fault(503, "WINDOW_MISMATCH", "滚动配额分桶不一致，禁止切换秒汇总");
    }
}
