package io.cloudweave.model;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.cloudweave.catalog.AgentSpec;
import io.cloudweave.governance.Quota;
import io.cloudweave.identity.MemberProfile.Channel;
import io.cloudweave.model.FaqRoutingProperties.Intent;
import io.cloudweave.runtime.Execution;

import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/** Exact membership in a reviewed equivalence class, never nearest-neighbor reuse of private replies. */
@Component
final class FaqRouting {
    private record Scope(String project, String agent, UUID release) {}
    private record Question(Scope scope, String text) {}
    record Grant(Scope scope, String intent, Channel channel, String client, String user, String model) {}
    record Choice(Grant grant, String approved, boolean preferred) {
        String model() {
            return grant.model();
        }
    }

    private final Map<Question, Intent> index;
    private final Cache<Grant, Boolean> verified;

    FaqRouting(FaqRoutingProperties config) {
        var entries = new HashMap<Question, Intent>();
        if (config.enabled()) {
            var keys = new HashSet<Question>();
            for (var intent : config.intents()) {
                var scope = new Scope(intent.project(), intent.agent(), intent.release());
                if (!keys.add(new Question(scope, intent.key())))
                    throw new IllegalArgumentException("Duplicate FAQ intent in release");
                for (var question : intent.questions()) {
                    if (entries.putIfAbsent(new Question(scope, question), intent) != null)
                        throw new IllegalArgumentException("Ambiguous FAQ question in release");
                }
            }
        }
        this.index = Map.copyOf(entries);
        this.verified = Caffeine.newBuilder().maximumSize(4096)
                .expireAfterWrite(Duration.ofSeconds(config.cacheSeconds())).build();
    }

    Intent match(Execution e) {
        if (index.isEmpty() || e.task.assessment() || e.actor.channel() == Channel.DELEGATED)
            return null;
        var run = e.task.run();
        var spec = e.spec;
        var input = e.task.input();
        if (!e.actor.canUse(run.agentKey()) || !e.actor.project().equals(e.task.project())
                || !e.actor.client().equals(e.task.client()) || !e.actor.user().equals(e.task.user())
                || spec.mode() != AgentSpec.Mode.CHAT || spec.usesHistory() || spec.usesTools()
                || spec.grounded() || spec.skillRef() != null || !spec.skill().isEmpty()
                || spec.studio() != null || spec.memoryRef() != null || spec.modelRef() == null
                || input.conversationId() != null || !spec.inputNames().isEmpty()
                || input.inputs() != null && !input.inputs().isEmpty()
                || e.messages.size() != 2 || !(e.messages.getFirst() instanceof SystemMessage system)
                || !spec.instructions().equals(system.getText())
                || !(e.messages.getLast() instanceof UserMessage user)
                || !input.message().equals(user.getText())) return null;
        var scope = new Scope(e.actor.project(), run.agentKey(), run.releaseId());
        return index.get(new Question(scope, input.message()));
    }

    Choice choose(Execution e, Intent intent, List<String> route, int input,
                  Function<String, ModelProfile> resolve) {
        String primary = e.spec.modelRef();
        var original = resolve.apply(primary);
        if (original.thinking()) return null;
        var candidate = intent.preferred();
        boolean cheaper = candidate != null && !candidate.equals(primary)
                && route.contains(candidate) && input <= intent.maxInputTokens()
                && e.quota().allowDowngrade()
                && meetsSaving(e.quota(), intent, input, original, resolve.apply(candidate));
        var grant = new Grant(new Scope(e.actor.project(), e.task.run().agentKey(), e.task.run().releaseId()),
                intent.key(), e.actor.channel(), e.actor.client(), e.actor.user(), cheaper ? candidate : primary);
        return new Choice(grant, intent.approvedAnswer(), cheaper);
    }

    // Compare configured prices using the same output ceiling. This is not a billing receipt.
    private static boolean meetsSaving(Quota quota, Intent intent, int input,
                                       ModelProfile primary, ModelProfile candidate) {
        if (candidate.thinking() || !Objects.equals(candidate.maxTokens(), primary.maxTokens())
                || candidate.streaming() != primary.streaming()) return false;
        var base = quota.prices().get(primary.provider() + "/" + primary.model());
        var lower = quota.prices().get(candidate.provider() + "/" + candidate.model());
        if (base == null || lower == null) return false;
        int cap = primary.maxTokens();
        return lower.input() <= base.input() && lower.output() <= base.output()
                && lower.cost(input, cap) * 100 <= base.cost(input, cap) * (100 - intent.minSavingPercent());
    }

    boolean hit(Choice choice) {
        return choice.approved() != null && Boolean.TRUE.equals(verified.getIfPresent(choice.grant()));
    }

    void confirm(Choice choice, String actualModel, String answer) {
        if (choice != null && choice.model().equals(actualModel)
                && choice.approved() != null && choice.approved().equals(answer))
            verified.put(choice.grant(), true);
    }
}
