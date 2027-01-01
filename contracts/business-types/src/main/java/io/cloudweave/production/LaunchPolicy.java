package io.cloudweave.production;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.identity.MemberProfile.Channel;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.util.*;

/** Limits are live project policy. Route selection never grants an application permission. */
public record LaunchPolicy(
        @NotNull @Size(max = 128) Map<String, @NotNull @Valid LibraryLimit> libraries,
        @NotNull @Valid SkillBudget skills,
        @NotNull @Valid Evidence evidence,
        @NotNull @Valid McpBreaker mcp,
        @NotNull @Size(max = 256) Map<String, @NotBlank String> teams,
        @NotNull @Size(max = 128) List<@NotNull @Valid Route> routes) {

    public record LibraryLimit(
            @Min(1) @Max(600000) int rpm,
            @Min(1) @Max(1000000000) int tpm,
            @NotNull @DecimalMin("0.001") @DecimalMax("1000000") @Digits(integer = 7, fraction = 3)
                    BigDecimal storageMB) {
        public long bytes() {
            return storageMB.movePointRight(6).longValueExact();
        }
    }

    public record SkillBudget(
            @Min(1) @Max(4096) int nameLayerTokens, @Min(1) @Max(32000) int contentLayerTokens) {}

    public record Evidence(
            @Min(64) @Max(16000) int overflowChars, @Min(32) @Max(4096) int summaryChars) {}

    public record McpBreaker(
            @Min(1) @Max(50) int threshold, @Min(1) @Max(3600) int cooldownSeconds) {}

    public record Route(
            @NotNull Channel channel, String team, String peer, @NotBlank String agent) {
        int priority() {
            return peer != null ? 2 : team != null ? 1 : 0;
        }
    }

    public static LaunchPolicy defaults() {
        return new LaunchPolicy(
                Map.of(),
                new SkillBudget(4096, 32000),
                new Evidence(16000, 512),
                new McpBreaker(3, 30),
                Map.of(),
                List.of());
    }

    public void check() {
        if (evidence.summaryChars >= evidence.overflowChars) throw Fault.invalid("证据节选需要短于外置阈值");
        libraries.keySet().forEach(Json::key);
        teams.forEach(
                (user, team) -> {
                    Json.key(user);
                    Json.key(team);
                });
        var selectors = new HashSet<List<String>>();
        for (var r : routes) {
            Json.key(r.agent);
            if (r.team != null && r.peer != null) throw Fault.invalid("同一条规则只能指定团队或成员");
            if (r.peer != null) Json.key(r.peer);
            if (r.team != null && !teams.containsValue(Json.key(r.team)))
                throw Fault.invalid("未绑定团队成员");
            if (!selectors.add(
                    List.of(
                            r.channel.name(),
                            Objects.toString(r.team, ""),
                            Objects.toString(r.peer, "")))) throw Fault.invalid("渠道与匹配条件重复");
        }
    }

    public String destination(Actor actor) {
        return routes.stream()
                .filter(r -> r.channel == actor.channel())
                .filter(r -> r.peer == null || r.peer.equals(actor.user()))
                .filter(r -> r.team == null || r.team.equals(teams.get(actor.user())))
                .max(Comparator.comparingInt(Route::priority))
                .map(Route::agent)
                .orElseThrow(Fault::missing);
    }
}
