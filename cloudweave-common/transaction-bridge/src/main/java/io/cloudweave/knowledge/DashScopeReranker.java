package io.cloudweave.knowledge;

import com.fasterxml.jackson.databind.JsonNode;

import io.cloudweave.common.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/**
 * Send only the authorized candidate window. Remote documents and identifiers are never trusted.
 */
@Component
final class DashScopeReranker implements Reranker {
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(4))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private final String key;
    private final Set<String> projects;
    private final URI endpoint;
    private final Json json;

    DashScopeReranker(
            Json json,
            @Value("${cw.rerank.key:}") String key,
            @Value("${cw.rerank.projects:}") Set<String> projects,
            @Value("${cw.rerank.test-port:0}") int testPort) {
        this.json = json;
        this.key = key;
        this.projects = projects;
        endpoint =
                URI.create(
                        testPort == 0
                                ? "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank"
                                : "http://127.0.0.1:" + testPort + "/rerank");
        if (testPort != 0 && !"fixture-only".equals(key))
            throw new IllegalStateException("Loopback requires the synthetic credential");
    }

    public void check(String project) {
        if (!projects.contains(project) || key.isBlank())
            throw new Fault(503, "RERANK_NOT_CONFIGURED", "当前项目未启用重排服务");
    }

    public Result rank(String project, String query, List<String> documents) {
        check(project);
        String body =
                json.write(
                        Map.of(
                                "model",
                                "qwen3.7-text-rerank",
                                "input",
                                Map.of("query", query, "documents", documents),
                                "parameters",
                                Map.of("top_n", documents.size(), "return_documents", false)));
        var request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(Duration.ofSeconds(12))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 429 || status == 408 || status >= 500) throw unavailable();
            if (status != 200) throw new Fault(502, "RERANK_REJECTED", "重排请求被拒绝");
            try {
                return parse(json.mapper().readTree(response.body()), documents.size());
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw malformed();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Fault(409, "RUN_STOPPED", "重排已停止");
        } catch (IOException e) {
            throw unavailable();
        }
    }

    static Result parse(JsonNode root, int size) {
        if (root == null) throw malformed();
        var results = root.path("output").path("results");
        if (!results.isArray() || results.size() != size) throw malformed();
        var seen = new HashSet<Integer>();
        var scores = new ArrayList<Score>();
        for (var item : results) {
            var idx = item.path("index");
            var value = item.path("relevance_score");
            if (!idx.isIntegralNumber()
                    || !idx.canConvertToInt()
                    || idx.asInt() < 0
                    || idx.asInt() >= size
                    || !seen.add(idx.asInt())
                    || !value.isNumber()
                    || !Double.isFinite(value.asDouble())
                    || value.asDouble() < 0
                    || value.asDouble() > 1) throw malformed();
            scores.add(new Score(idx.asInt(), value.asDouble()));
        }
        scores.sort(
                Comparator.comparingDouble(Score::relevance)
                        .reversed()
                        .thenComparingInt(Score::index));
        return new Result(List.copyOf(scores), root.path("usage").path("total_tokens").asInt(0));
    }

    private static Fault unavailable() {
        return new Fault(503, "RERANK_UNAVAILABLE", "重排服务暂不可用");
    }

    private static Fault malformed() {
        return new Fault(502, "RERANK_PROTOCOL", "重排结果与候选集不一致");
    }
}
