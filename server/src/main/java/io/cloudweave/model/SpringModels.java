package io.cloudweave.model;

import io.cloudweave.common.Fault;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.*;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

@Component
class SpringModels implements ModelPort {
    private final ModelProperties config;
    private final OpenAiChatModel chat;
    private final OpenAiEmbeddingModel vectors;

    SpringModels(ModelProperties config) {
        this.config = config;
        RetryTemplate once = RetryTemplate.builder().maxAttempts(1).build();
        chat =
                config.chatKey().isBlank()
                        ? null
                        : OpenAiChatModel.builder()
                                .openAiApi(client(config.chatUrl(), config.chatKey()))
                                .defaultOptions(options().build())
                                .retryTemplate(once)
                                .build();
        vectors =
                config.embedKey().isBlank()
                        ? null
                        : new OpenAiEmbeddingModel(
                                client(config.embedUrl(), config.embedKey()),
                                MetadataMode.NONE,
                                OpenAiEmbeddingOptions.builder()
                                        .model(config.embedName())
                                        .dimensions(1024)
                                        .build(),
                                once);
    }

    private static OpenAiApi client(String url, String key) {
        URI uri = URI.create(url);
        if (!"https".equals(uri.getScheme()) || uri.getUserInfo() != null)
            throw new IllegalArgumentException("A secure model endpoint is required");
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(40));
        return OpenAiApi.builder()
                .baseUrl(url)
                .apiKey(key)
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .build();
    }

    private OpenAiChatOptions.Builder options() {
        return OpenAiChatOptions.builder()
                .model(config.chatName())
                .maxTokens(2048)
                .internalToolExecutionEnabled(false);
    }

    private OpenAiChatModel chat() {
        if (chat == null) throw new Fault(503, "CHAT_NOT_CONFIGURED", "未配置对话模型");
        return chat;
    }

    @Override
    public String stream(List<Message> messages, Consumer<String> delta) {
        StringBuilder answer = new StringBuilder();
        chat().stream(new Prompt(messages, options().build()))
                .mapNotNull(r -> r.getResult() == null ? null : r.getResult().getOutput().getText())
                .filter(s -> !s.isEmpty())
                .bufferTimeout(20, Duration.ofMillis(180), true)
                .filter(batch -> !batch.isEmpty())
                .map(batch -> String.join("", batch))
                .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .doOnNext(
                        chunk -> {
                            answer.append(chunk);
                            delta.accept(chunk);
                        })
                .blockLast(Duration.ofSeconds(100));
        if (answer.toString().isBlank()) throw new Fault(502, "EMPTY_RESPONSE", "模型没有返回可用正文");
        return answer.toString();
    }

    @Override
    public AssistantMessage decide(List<Message> messages, List<ToolCallback> allowed) {
        var spec = options().toolCallbacks(allowed);
        if (config.chatName().startsWith("deepseek-v4"))
            spec.extraBody(Map.of("thinking", Map.of("type", "disabled")));
        var request = new Prompt(messages, spec.build());
        return chat().call(request).getResult().getOutput();
    }

    @Override
    public float[] embed(String input) {
        if (vectors == null) throw new Fault(503, "EMBED_NOT_CONFIGURED", "未配置向量模型");
        try {
            float[] result = vectors.embed(input);
            if (result.length != 1024)
                throw new IllegalStateException("Embedding dimension mismatch");
            return result;
        } catch (RuntimeException ex) {
            throw new Fault(503, "EMBEDDING_FAILED", "向量服务暂不可用");
        }
    }

    @Override
    public String embeddingModel() {
        return config.embedName();
    }
}
