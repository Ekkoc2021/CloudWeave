package io.cloudweave.catalog;

import io.cloudweave.common.Fault;
import io.cloudweave.common.Json;
import io.cloudweave.identity.Actor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

/** Deployment-owned controls. A caller cannot weaken the gate in the publish request. */
@Component
public final class ReleasePolicy {
    public record Evidence(UUID plan, UUID baseline, UUID candidate, UUID suite, UUID release) {
        public boolean complete() {
            return plan != null
                    && baseline != null
                    && candidate != null
                    && suite != null
                    && release != null;
        }
    }

    /** Scheduling commits before the HTTP pending response. Verification joins the switch transaction. */
    public interface Regression {
        boolean prepare(Actor actor, String key, long revision, Long deploymentVersion);
        void verify(Actor actor, String key, UUID candidate);
    }

    public interface Verifier {
        void check(Actor actor, String shadow, UUID candidate, Evidence evidence);
    }

    public record CanaryLimits(int minimum, int maxError, int maxPercent) {
        public CanaryLimits {
            if (minimum < 1
                    || minimum > 10000
                    || maxError < 1
                    || maxError > 100
                    || maxPercent < 1
                    || maxPercent > 99) throw new IllegalArgumentException("强制灰度参数超出范围");
        }

        boolean permits(int samples, int error, int percent) {
            return samples >= minimum && error <= maxError && percent <= maxPercent;
        }
    }

    private final CanaryLimits limits;
    private final boolean requireVersion;
    private final Map<String, String> shadowByTarget;
    private final Set<String> canaryOnly;

    public ReleasePolicy(
            @Value("${cw.release.require-version:${CW_RELEASE_REQUIRE_VERSION:false}}")
                    boolean requireVersion,
            @Value("${cw.release.evaluation-gates:${CW_RELEASE_EVALUATION_GATES:}}") String gates,
            @Value("${cw.release.canary-only:${CW_RELEASE_CANARY_ONLY:}}") String canaries,
            @Value("${cw.release.canary-minimum:${CW_RELEASE_CANARY_MINIMUM:20}}") int minimum,
            @Value("${cw.release.canary-max-error:${CW_RELEASE_CANARY_MAX_ERROR:5}}") int maxError,
            @Value("${cw.release.canary-max-percent:${CW_RELEASE_CANARY_MAX_PERCENT:10}}")
                    int maxPercent) {
        this.limits = new CanaryLimits(minimum, maxError, maxPercent);
        this.requireVersion = requireVersion;
        Map<String, String> pairs = new HashMap<>();
        if (!gates.isBlank()) {
            for (String item : gates.split(",", -1)) {
                var parts = item.strip().split("=", -1);
                if (parts.length != 2
                        || parts[0].endsWith("/" + parts[1])
                        || pairs.put(target(parts[0]), Json.key(parts[1])) != null)
                    throw new IllegalArgumentException("发布门禁需配置唯一 项目/应用=同项目影子应用");
            }
        }
        this.shadowByTarget = Map.copyOf(pairs);
        Set<String> forced = new HashSet<>();
        if (!canaries.isBlank())
            for (String item : canaries.split(",", -1)) forced.add(target(item.strip()));
        this.canaryOnly = Set.copyOf(forced);
    }

    private static String target(String path) {
        String[] pair = path.split("/", -1);
        if (pair.length != 2) throw new IllegalArgumentException("发布目标须为 项目/应用");
        return Json.key(pair[0]) + "/" + Json.key(pair[1]);
    }

    String shadow(Actor a, String key) {
        return shadowByTarget.get(a.project() + "/" + key);
    }

    boolean requiresCanary(Actor a, String key) {
        return canaryOnly.contains(a.project() + "/" + key);
    }

    CanaryLimits canaryLimits(Actor a, String key) {
        return requiresCanary(a, key) ? limits : null;
    }

    public boolean permitsCanary(Actor a, String key, int samples, int maxError, int percent) {
        return !requiresCanary(a, key) || limits.permits(samples, maxError, percent);
    }

    public void checkCanary(Actor a, String key, int samples, int maxError, int percent) {
        if (!permitsCanary(a, key, samples, maxError, percent)) {
            throw Fault.conflict(
                    "灰度需至少 %d 个样本，错误阈值最多 %d%%，流量最多 %d%%"
                            .formatted(limits.minimum(), limits.maxError(), limits.maxPercent()));
        }
    }

    void checkVersion(Actor a, String key, long actual, boolean linear, Long expected) {
        if (expected == null) {
            if (requireVersion || !linear || shadow(a, key) != null || requiresCanary(a, key))
                throw Fault.conflict("当前变更须提交线上状态版本，请刷新应用后操作");
        } else if (expected != actual) {
            throw Fault.conflict("线上状态已变化，请刷新应用后确认");
        }
    }
}
