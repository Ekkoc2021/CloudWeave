package io.cloudweave.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.protobuf.ByteString;
import io.cloudweave.common.Fault;
import io.cloudweave.domain.v1.Call;
import io.cloudweave.domain.v1.Reply;
import io.cloudweave.telemetry.DomainTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.*;
import java.security.spec.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/** Requests are bound to their verb, caller, transaction, timestamp and payload.
 * No Java polymorphic deserialization. Never log a credential, prompt or body. */
@Component
public final class Channel {
    private static final Logger log = LoggerFactory.getLogger(Channel.class);
    private final Cache<String, Boolean> seen = Caffeine.newBuilder()
            .maximumSize(100_000).expireAfterWrite(Duration.ofMinutes(2)).build();
    private final String domain;
    private final PrivateKey signing;
    private final Map<String, PublicKey> keys = new HashMap<>();
    private final ObjectMapper json;
    private final DomainTelemetry telemetry;

    public Channel(Environment env, ObjectMapper json) throws GeneralSecurityException {
        this(env, json, new DomainTelemetry(env.getRequiredProperty("cw.domain"),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 0));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public Channel(Environment env, ObjectMapper json, DomainTelemetry telemetry) throws GeneralSecurityException {
        this.telemetry = telemetry;
        this.json = json;
        this.domain = env.getRequiredProperty("cw.domain");
        var factory = KeyFactory.getInstance("Ed25519");
        var decode = Base64.getDecoder();
        signing = factory.generatePrivate(new PKCS8EncodedKeySpec(
                decode.decode(env.getRequiredProperty("cw.rpc.private"))));
        for (var item : env.getRequiredProperty("cw.rpc.peers").split(",")) {
            var pair = item.split("=", 2);
            var key = factory.generatePublic(new X509EncodedKeySpec(decode.decode(pair[1])));
            if (keys.put(pair[0], key) != null) throw new IllegalArgumentException("duplicate peer");
        }
        if (!valid(request("startup", domain))) throw new IllegalStateException("RPC identity mismatch");
    }

    public Call request(String action, Object value) {
        return request(action, value, "");
    }

    public Call request(String action, Object value, String xid) {
        var unsigned = Call.newBuilder().setCaller(domain).setAction(action)
                .setId(UUID.randomUUID().toString()).setIssued(System.currentTimeMillis())
                .setTraceparent(DomainTelemetry.carrier())
                .setXid(xid).setBody(encode(value)).build();
        try {
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(signing);
            signature.update(unsigned.toByteArray());
            return unsigned.toBuilder().setSignature(ByteString.copyFrom(signature.sign())).build();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("RPC signing failed");
        }
    }

    private boolean valid(Call call) {
        if (!keys.containsKey(call.getCaller())) return false;
        try {
            var signature = Signature.getInstance("Ed25519");
            signature.initVerify(keys.get(call.getCaller()));
            signature.update(call.toBuilder().clearSignature().build().toByteArray());
            return signature.verify(call.getSignature().toByteArray());
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    public <T> Reply serve(Call call, String action, Set<String> allowed, Class<T> type, Function<T, ?> work) {
        long now = System.currentTimeMillis();
        if (!action.equals(call.getAction()) || !allowed.contains(call.getCaller())
                || call.getIssued() < now - 60_000 || call.getIssued() > now + 5_000
                || call.getId().length() != 36 || call.getBody().size() > 8 * 1024 * 1024
                || call.getTraceparent().length() > 55
                || (!action.equals("model.prepare") && !call.getXid().isEmpty())
                || !valid(call) || seen.asMap().putIfAbsent(call.getId(), true) != null) {
            // A rejected request must never select a parent trace or a metric label.
            try (var rejected = telemetry.rpc(action, "unknown", "")) {
                rejected.finish(403);
                return failure(Fault.forbidden());
            }
        }
        try (var span = telemetry.rpc(action, call.getCaller(), call.getTraceparent())) {
            int status = 503;
            try {
                var request = decode(call.getBody(), type);
                if (request instanceof Messages.Reservation r) span.link(r.run());
                if (request instanceof Messages.Invoke r) span.link(r.run());
                if (request instanceof Messages.Search r) span.link(r.run());
                var value = work.apply(request);
                if (value instanceof io.cloudweave.runtime.Run run) span.link(run.runId());
                var result = success(value);
                status = value instanceof DomainTelemetry.BusinessStatus observed ? observed.telemetryStatus() : 200;
                if (action.equals("model.prepare") && Boolean.FALSE.equals(value)) status = 429;
                log.debug("domain rpc={} from={} id={} ok", action, call.getCaller(), call.getId());
                return result;
            } catch (Fault fault) {
                status = fault.status;
                return failure(fault);
            } catch (RuntimeException ex) {
                log.warn("domain rpc={} id={} errorType={}", action, call.getId(), ex.getClass().getSimpleName());
                return failure(new Fault(503, "DOMAIN_UNAVAILABLE", "业务服务暂不可用"));
            } finally {
                span.finish(status);
            }
        }
    }

    private Reply failure(Fault fault) {
        return Reply.newBuilder().setStatus(fault.status).setCode(fault.code)
                .setMessage(fault.getMessage()).build();
    }

    public Reply success(Object value) {
        return Reply.newBuilder().setStatus(200).setBody(encode(value)).build();
    }

    /** Verify a durable receipt, never a command. Redelivery is allowed only because the
     * business transaction uses a single-use ticket and verifies the exact expected payload. */
    public boolean attests(String evidence, String issuer, String action, Object expected) {
        if (evidence == null || evidence.length() > 8192) return false;
        try {
            var signed = Call.parseFrom(Base64.getDecoder().decode(evidence));
            return issuer.equals(signed.getCaller()) && action.equals(signed.getAction())
                    && signed.getXid().isEmpty() && signed.getBody().equals(encode(expected)) && valid(signed);
        } catch (IOException | IllegalArgumentException invalid) {
            return false;
        }
    }

    public <T> T read(Reply reply, Class<T> type) {
        if (reply.getStatus() != 200)
            throw new Fault(reply.getStatus(), reply.getCode(), reply.getMessage());
        return decode(reply.getBody(), type);
    }

    private ByteString encode(Object value) {
        try {
            return ByteString.copyFrom(json.writeValueAsBytes(value));
        } catch (IOException e) {
            throw new IllegalStateException("Invalid RPC message");
        }
    }

    private <T> T decode(ByteString bytes, Class<T> type) {
        try {
            return json.readValue(bytes.newInput(), type);
        } catch (IOException e) {
            throw new Fault(502, "DOMAIN_PROTOCOL", "业务服务消息格式无效");
        }
    }
}
