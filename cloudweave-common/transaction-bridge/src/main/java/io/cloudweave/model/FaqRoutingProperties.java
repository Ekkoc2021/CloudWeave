package io.cloudweave.model;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.UUID;

/** Operator-approved public FAQ variants. Releases and model references must be pinned. */
@ConfigurationProperties(prefix = "cw.faq-routing", ignoreUnknownFields = false)
public record FaqRoutingProperties(boolean enabled, int cacheSeconds, List<Intent> intents) {
    public record Intent(
            String project,
            String agent,
            UUID release,
            String key,
            List<String> questions,
            String preferred,
            int minSavingPercent,
            int maxInputTokens,
            String approvedAnswer) {
        public Intent {
            if (!name(project) || !name(agent) || !name(key) || release == null
                    || questions == null || questions.isEmpty() || questions.size() > 64
                    || questions.stream().anyMatch(q -> !literal(q, 160)))
                throw new IllegalArgumentException("FAQ needs a scope and 1–64 literal questions");
            if (preferred != null && (!preferred.matches("[a-z][a-z0-9._-]{0,63}@[1-9][0-9]{0,17}")
                    || minSavingPercent < 1 || minSavingPercent > 99
                    || maxInputTokens < 1 || maxInputTokens > 8192))
                throw new IllegalArgumentException("FAQ needs a pinned model, saving and input limit");
            if (approvedAnswer == null && preferred == null
                    || approvedAnswer != null && !literal(approvedAnswer, 2048))
                throw new IllegalArgumentException("FAQ requires a valid route or approved literal answer");
            questions = List.copyOf(questions);
        }

        private static boolean literal(String text, int max) {
            return text != null && !text.isBlank() && text.length() <= max
                    && text.equals(text.strip()) && text.chars().noneMatch(Character::isISOControl);
        }

        private static boolean name(String name) {
            return name != null && name.matches("[a-z][a-z0-9._-]{0,63}");
        }
    }

    public FaqRoutingProperties {
        intents = intents == null ? List.of() : List.copyOf(intents);
        if (intents.size() > 128 || enabled && intents.isEmpty()
                || cacheSeconds < 0 || cacheSeconds > 600
                || enabled && cacheSeconds == 0 && intents.stream().anyMatch(i -> i.approvedAnswer() != null))
            throw new IllegalArgumentException("FAQ requires 1–128 intents and 1–600s TTL when caching");
    }
}
