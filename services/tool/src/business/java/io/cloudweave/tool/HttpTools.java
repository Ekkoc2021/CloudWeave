package io.cloudweave.tool;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.tool.EnterpriseSettings.ConnectionMode;
import io.cloudweave.tool.EnterpriseSettings.Operation;
import io.cloudweave.tool.McpContracts.*;

import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Read-only JSON transports. Credentials remain in deployment settings. */
@Component
final class HttpTools {
    private final EnterpriseSettings settings;
    private final Json json;
    private final HttpClient client = newClient();

    private static HttpClient newClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    HttpTools(EnterpriseSettings settings, Json json) {
        this.settings = settings;
        this.json = json;
    }

    Verified verify(Operation op, JsonNode schema, String pointer) {
        ContractSchema.check(schema);
        if (!op.fields().containsAll(ContractSchema.names(schema))
                || !McpContracts.objectKey(schema, op.field()))
            throw Fault.invalid("字段超出白名单或缺少必填对象标识");
        if (op.method().equals("GET"))
            for (var field : schema.get("properties"))
                if ("object".equals(field.path("type").asText())
                        || "array".equals(field.path("type").asText())
                                && (Set.of("array", "object")
                                                .contains(field.path("items").path("type").asText())
                                        || field.path("minItems").asInt() < 1))
                    throw Fault.invalid("GET 只支持标量或非空标量数组");
        if (pointer == null
                || !pointer.matches("(/[A-Za-z0-9_.-]+){0,8}")
                || pointer.length() > 160) throw Fault.invalid("响应提取路径须为 JSON Pointer");
        var contract =
                json.mapper()
                        .createObjectNode()
                        .put("http", op.method())
                        .put("path", op.path())
                        .put("field", op.field())
                        .put("pointer", pointer);
        contract.set("inputSchema", schema);
        return new Verified(
                new Preview(op.remote(), op.field(), op.method() + " " + op.path(), schema),
                JointAccess.pin(contract, settings.joint(op.project(), op.alias()), json));
    }

    boolean current(Operation op, JsonNode contract) {
        try {
            return verify(op, contract.path("inputSchema"), contract.path("pointer").asText())
                    .contract()
                    .equals(contract);
        } catch (Fault ex) {
            return false;
        }
    }

    static URI address(Operation op, JsonNode args) {
        String path = op.path();
        StringJoiner query = new StringJoiner("&");
        if (op.method().equals("GET")) {
            var names = args.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (args.get(name).isArray()) {
                    for (var element : args.get(name))
                        query.add(
                                name
                                        + "="
                                        + URLEncoder.encode(
                                                        element.asText(), StandardCharsets.UTF_8)
                                                .replace("+", "%20"));
                    continue;
                }
                String value = args.get(name).asText();
                if (name.equals(op.field()) && path.contains("{" + name + "}")) {
                    if (!Rights.validValue(value) || Set.of(".", "..").contains(value))
                        throw Fault.invalid("无效对象标识");
                    path = path.replace("{" + name + "}", value);
                } else
                    query.add(
                            name
                                    + "="
                                    + URLEncoder.encode(value, StandardCharsets.UTF_8)
                                            .replace("+", "%20"));
            }
        }
        if (query.length() > 8192) throw Fault.invalid("查询参数编码后过长");
        return URI.create(op.origin() + path + (query.length() == 0 ? "" : "?" + query));
    }

    String execute(UUID run, Target target, JsonNode args, Runnable beforeCall) {
        var b = target.binding();
        var op =
                settings.find(b.project(), target.server(), target.remote())
                        .orElseThrow(Fault::forbidden);
        if (!op.address().equals(b.endpoint()) || !current(op, target.contract()))
            throw Fault.forbidden();
        var request =
                HttpRequest.newBuilder(address(op, args))
                        .timeout(Duration.ofMillis(op.timeoutMs()))
                        .header("Accept", "application/json");
        if (op.bearer() != null && !op.bearer().isBlank())
            request.header("Authorization", "Bearer " + op.bearer());
        if (op.method().equals("POST"))
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(args.toString()));
        beforeCall.run();
        var attempt = new HttpAttempt(run);
        request.header(HttpAttempt.HEADER, attempt.callId());
        // Never replay a POST. A private client cannot borrow a stale connection.
        boolean isolated = op.connectionMode() == ConnectionMode.ISOLATED;
        var transport = isolated ? newClient() : client;
        try {
            var response =
                    transport.sendAsync(
                            request.build(),
                            info -> {
                                attempt.headers(info.statusCode());
                                return new CappedBody();
                            });
            HttpResponse<byte[]> reply;
            try {
                reply = response.get(op.timeoutMs(), TimeUnit.MILLISECONDS);
            } finally {
                if (!response.isDone()) response.cancel(true);
            }
            int status = reply.statusCode();
            if (status == 429)
                throw attempt.unavailable(op.connectionMode(), HttpAttempt.Reason.RATE_LIMIT);
            if (status >= 500)
                throw attempt.unavailable(op.connectionMode(), HttpAttempt.Reason.SERVER_ERROR);
            if (status < 200 || status >= 300) throw new Fault(502, "HTTP_REJECTED", "业务接口拒绝调用");
            String mime =
                    reply.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .split(";")[0]
                            .strip()
                            .toLowerCase(Locale.ROOT);
            if (!mime.equals("application/json") && !mime.endsWith("+json")) throw invalid();
            JsonNode result;
            try {
                result =
                        ContractSchema.parse(new String(reply.body(), StandardCharsets.UTF_8))
                                .at(target.contract().path("pointer").asText());
            } catch (Fault bad) {
                throw invalid();
            }
            if (result.isMissingNode()
                    || result.isNull()
                    || result.toString().length() > target.maxChars()) throw invalid();
            return result.toString();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw attempt.unavailable(op.connectionMode(), HttpAttempt.Reason.INTERRUPTED);
        } catch (ExecutionException | TimeoutException | CancellationException ex) {
            if (ex.getCause() instanceof Fault invalid) throw invalid;
            throw attempt.unavailable(op.connectionMode(), HttpAttempt.classify(ex));
        } finally {
            if (isolated) transport.shutdownNow();
        }
    }

    private static Fault invalid() {
        return new Fault(502, "TOOL_OUTPUT", "未得到有效 JSON 结果或超过输出上限");
    }

    /**
     * Bound memory before decoding and cancel the response as soon as it exceeds the wire limit.
     */
    private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        Flow.Subscription stream;

        public CompletionStage<byte[]> getBody() {
            return result;
        }

        public void onSubscribe(Flow.Subscription s) {
            stream = s;
            s.request(1);
        }

        public void onNext(List<ByteBuffer> chunks) {
            for (var b : chunks) {
                if (b.remaining() > 65536 - data.size()) {
                    stream.cancel();
                    result.completeExceptionally(invalid());
                    return;
                }
                byte[] bytes = new byte[b.remaining()];
                b.get(bytes);
                data.writeBytes(bytes);
            }
            stream.request(1);
        }

        public void onError(Throwable e) {
            result.completeExceptionally(e);
        }

        public void onComplete() {
            result.complete(data.toByteArray());
        }
    }
}
