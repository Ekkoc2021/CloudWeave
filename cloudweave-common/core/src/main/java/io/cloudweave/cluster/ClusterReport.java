package io.cloudweave.cluster;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Per-process cumulative counters. No access tokens, message bodies, addresses or user identifiers. */
@Component
@ConditionalOnProperty(name = "cw.node.report", havingValue = "true")
final class ClusterReport {
    private static final Logger LOG = LoggerFactory.getLogger(ClusterReport.class);
    private final NodeRoles roles;
    private final MeterRegistry meters;

    ClusterReport(NodeRoles roles, MeterRegistry meters) {
        this.roles = roles;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${cw.node.report-ms:60000}")
    void report() {
        LOG.info("cluster roles={} lane={} ingressRejected={} redisFallback={} sharedVectorHits={} "
                        + "releaseLocal={} releaseShared={} invalidCacheEntry={} mqSent={} mqRetry={} mqReceived={} mqIgnored={} mqErrors={}",
                roles.enabled(), roles.lane(), total("redis.operations", "reject"),
                total("redis.operations", "fallback"), hits("vectors"),
                total("redis.operations", "local"), hits("release"), total("redis.operations", "invalid"),
                total("rocket.delivery", "sent"), total("rocket.delivery", "retry"),
                total("rocket.delivery", "received"), total("rocket.delivery", "ignored"),
                total("rocket.delivery", "receive_error"));
    }

    private long hits(String feature) {
        return (long) meters.find("cw.redis.operations").tags("feature", feature, "outcome", "hit").counters()
                .stream().mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    private long total(String metric, String outcome) {
        return (long) meters.find("cw." + metric).tag("outcome", outcome).counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }
}
