package io.cloudweave.compat;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.boot.SpringBootVersion;
import org.springframework.core.SpringVersion;
import org.springframework.retry.support.RetryTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static org.junit.jupiter.api.Assertions.*;

class ModelGraphTest {
    @Test
    void checkFrameworkGeneration() throws ReflectiveOperationException {
        assertTrue(SpringBootVersion.getVersion().startsWith("3.5."));
        assertTrue(SpringVersion.getVersion().startsWith("6.2."));
        // A broad dependency BOM once forced Spring 5 into a Boot 3 application.
        Class.forName("org.springframework.core.io.support.SpringFactoriesLoader")
                .getMethod("forDefaultResourceLocation");
        assertEquals(2, new ObjectMapper().version().getMajorVersion());
    }

    @Test
    @Timeout(25)
    void authorizedGraphBranchCallsLocalSpringAiEndpointOnlyOnce() throws Exception {
        var calls = new AtomicInteger();
        HttpServer endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var input = new ObjectMapper().readTree(exchange.getRequestBody());
                if (!input.path("model").asText().equals("cw-synthetic")
                        || !input.path("messages").get(0).path("content").asText().contains("东区金标")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                byte[] response = """
                        {"id":"cw86","object":"chat.completion","created":1,"model":"cw-synthetic",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"修复目标为4小时"},
                         "finish_reason":"stop"}],"usage":{"prompt_tokens":8,"completion_tokens":5,"total_tokens":13}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        endpoint.start();
        try {
            var api = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + endpoint.getAddress().getPort())
                    .apiKey("synthetic-local").build();
            var model = OpenAiChatModel.builder().openAiApi(api)
                    .defaultOptions(OpenAiChatOptions.builder().model("cw-synthetic").build())
                    .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
            var graph = new StateGraph("cw86", KeyStrategy.builder()
                    .addStrategy("allowed").addStrategy("answer").build())
                    .addNode("check", (state, config) -> CompletableFuture.completedFuture(
                            Map.of("allowed", config.metadata("access").orElseThrow())))
                    .addNode("generate", (state, config) -> CompletableFuture.completedFuture(
                            Map.of("answer", model.call("东区金标修复目标是多少？"))))
                    .addEdge(StateGraph.START, "check")
                    .addConditionalEdges("check",
                            edge_async(s -> s.value("allowed", false) ? "yes" : "no"),
                            Map.of("yes", "generate", "no", StateGraph.END))
                    .addEdge("generate", StateGraph.END)
                    .compile(CompileConfig.builder().saverConfig(new SaverConfig()).build());
            for (boolean allow : new boolean[]{false, true}) {
                var config = RunnableConfig.builder().threadId("case-" + allow)
                        .addMetadata("access", allow).build();
                var state = graph.invoke(Map.of("allowed", false), config).orElseThrow();
                assertEquals(allow ? "修复目标为4小时" : "", state.value("answer", ""));
                assertEquals(allow ? 1 : 0, calls.get());
            }
        } finally {
            endpoint.stop(0);
        }
    }
}
