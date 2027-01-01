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

import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

class SpringModels implements ModelPort {
    @Component
    static final class Factory implements ModelClientFactory {
        @Override
        public ModelPort create(ModelProfile profile, ProviderSettings.Backend backend) {
            return new SpringModels(profile, backend.url(), backend.key());
        }
    }

    private final ModelProfile profile;
    private final ThinkingChat thinking;
    private final Consumer<String> reasoning;
    private final java.util.function.BiConsumer<Integer, Integer> receipt;

    private SpringModels(
            SpringModels source,
            java.util.function.BiConsumer<Integer, Integer> receipt,
            Consumer<String> reasoning) {
        this.profile = source.profile;
        this.thinking = source.thinking;
        this.reasoning = reasoning;
        this.chat = source.chat;
        this.vectors = source.vectors;
        this.receipt = receipt;
    }

    public ModelPort observed(java.util.function.BiConsumer<Integer, Integer> usage) {
        return new SpringModels(this, usage, reasoning);
    }

    @Override
    public ModelPort withThinking(Consumer<String> observer) {
        return thinking == null ? this : new SpringModels(this, receipt, observer);
    }

    private void report(org.springframework.ai.chat.model.ChatResponse result) {
        var usage = result.getMetadata().getUsage();
        if (usage != null) receipt.accept(usage.getPromptTokens(), usage.getCompletionTokens());
    }

    private final OpenAiChatModel chat;
    private final OpenAiEmbeddingModel vectors;

    SpringModels(ModelProfile profile, String url, String key) {
        this.profile = profile;
        this.receipt = (a, b) -> {};
        RetryTemplate once = RetryTemplate.builder().maxAttempts(1).build();
        boolean configured = key != null && !key.isBlank();
        reasoning = ignored -> {};
        thinking = configured && profile.thinking() ? new ThinkingChat(profile, url, key) : null;
        chat =
                configured && thinking == null && profile.kind() == ModelProfile.Kind.CHAT
                        ? OpenAiChatModel.builder()
                                .openAiApi(client(url, key))
                                .defaultOptions(options().build())
                                .retryTemplate(once)
                                .build()
                        : null;
        vectors =
                configured && profile.kind() == ModelProfile.Kind.EMBEDDING
                        ? new OpenAiEmbeddingModel(
                                client(url, key),
                                MetadataMode.NONE,
                                OpenAiEmbeddingOptions.builder()
                                        .model(profile.model())
                                        .dimensions(1024)
                                        .build(),
                                once)
                        : null;
    }

    private static OpenAiApi client(String url, String key) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(40));
        return OpenAiApi.builder()
                .baseUrl(url)
                .apiKey(key)
                .responseErrorHandler(ProviderErrors.handler())
                .webClientBuilder(
                        org.springframework.web.reactive.function.client.WebClient.builder()
                                .filter(ProviderErrors.filter()))
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .build();
    }

    private OpenAiChatOptions.Builder options() {
        return OpenAiChatOptions.builder()
                .model(profile.model())
                .maxTokens(profile.maxTokens())
                .temperature(profile.temperature())
                .internalToolExecutionEnabled(false);
    }

    private OpenAiChatModel chat() {
        if (chat == null) throw new Fault(503, "CHAT_NOT_CONFIGURED", "未配置对话模型");
        return chat;
    }

    @Override
    public String stream(List<Message> messages, Consumer<String> delta) {
        if (thinking != null)
            return thinking.request(messages, List.of(), delta, reasoning, receipt).getText();
        if (!profile.streaming()) {
            var result = chat().call(new Prompt(messages, options().build()));
            report(result);
            var reply = result.getResult().getOutput();
            if (reply.getText() == null || reply.getText().isBlank())
                throw new Fault(502, "EMPTY_RESPONSE", "无有效正文");
            delta.accept(reply.getText());
            return reply.getText();
        }
        StringBuilder answer = new StringBuilder();
        chat().stream(new Prompt(messages, options().streamUsage(true).build()))
                .doOnNext(this::report)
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
        if (thinking != null)
            return thinking.request(messages, allowed, ignored -> {}, reasoning, receipt);
        var spec = options();
        if (!allowed.isEmpty()) spec.toolCallbacks(allowed);
        if (profile.model().startsWith("deepseek-v4"))
            spec.extraBody(Map.of("thinking", Map.of("type", "disabled")));
        var request = new Prompt(messages, spec.build());
        var response = chat().call(request);
        report(response);
        return response.getResult().getOutput();
    }

    @Override
    public float[] embed(String input) {
        return embedBatch(List.of(input)).getFirst();
    }

    @Override
    public List<float[]> embedBatch(List<String> inputs) {
        if (vectors == null) throw new Fault(503, "EMBED_NOT_CONFIGURED", "未配置向量模型");
        try {
            var response =
                    vectors.call(
                            new org.springframework.ai.embedding.EmbeddingRequest(inputs, null));
            var usage = response.getMetadata().getUsage();
            if (usage != null) receipt.accept(usage.getPromptTokens(), 0);
            float[][] result = new float[inputs.size()][];
            for (var item : response.getResults()) {
                int i = item.getIndex();
                if (i < 0
                        || i >= result.length
                        || result[i] != null
                        || item.getOutput().length != 1024)
                    throw new IllegalStateException("Embedding index or dimension mismatch");
                result[i] = item.getOutput();
            }
            return List.of(result);
        } catch (RuntimeException ex) {
            var status = ProviderErrors.classify(ex);
            var failure = status.reason() == null
                    ? new Fault(502, "EMBEDDING_REJECTED", "向量请求被拒绝或响应无效")
                    : new Fault(503, "EMBEDDING_FAILED", "向量服务暂不可用");
            // Preserve only sanitized metadata for pool cooling. The public vector contract is unchanged.
            failure.initCause(new ProviderErrors.Remote(status));
            throw failure;
        }
    }

    @Override
    public String embeddingModel() {
        return profile.model();
    }
}
