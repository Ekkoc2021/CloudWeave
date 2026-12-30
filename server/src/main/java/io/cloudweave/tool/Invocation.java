package io.cloudweave.tool;

import io.cloudweave.common.*;
import io.cloudweave.identity.*;
import io.cloudweave.runtime.Run;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;

/** A ticket authorizes exactly one execution, with at most one dispatch per listed tool. */
final class Invocation {
    private Invocation() {}

    enum Mode {
        AUTO,
        DENY,
        SINGLE,
        DUAL
    }

    enum Action {
        APPROVE,
        REJECT
    }

    enum State {
        PENDING,
        APPROVED,
        REJECTED,
        USED,
        INVALIDATED,
        EXPIRED
    }

    record Rule(@NotBlank String tool, @NotNull Mode mode) {}

    record Change(
            @NotNull @PositiveOrZero Long expectedRevision,
            @Min(60) @Max(86400) int ttlSeconds,
            @NotNull @Size(max = 128) List<@NotNull @Valid Rule> rules) {}

    record Policy(long revision, int ttlSeconds, List<Rule> rules) {
        Mode mode(String tool) {
            for (var r : rules) if (r.tool.equals(tool)) return r.mode;
            return Mode.AUTO;
        }
    }

    record Settings(long revision, int ttlSeconds, List<Rule> rules, List<String> available) {}

    record Decision(
            @NotNull @Positive Long expectedVersion,
            @NotNull Action action,
            @NotBlank @Size(max = 300) String reason) {}

    record Resource(String tool, String object) {}

    record Note(String reviewer, Action action, String reason, Instant createdAt) {}

    record Vote(Note note, String client, Instant until) {}

    record Receipt(
            UUID id,
            long version,
            String agentKey,
            UUID releaseId,
            String requester,
            State status,
            int required,
            long approved,
            List<Resource> tools,
            Instant expiresAt,
            Instant createdAt,
            List<String> reviewers,
            List<Note> decisions) {}

    // Signatures and credential epochs are internal. A second sensitive payload is never stored.
    record Claim(String tool, String object, String fingerprint, boolean joint) {
        static Claim of(
                Json json,
                McpContracts.Target target,
                com.fasterxml.jackson.databind.JsonNode args) {
            var b = target.binding();
            var details =
                    Arrays.asList(
                            target.server(),
                            target.remote(),
                            b.endpoint(),
                            b.parameter(),
                            target.contract(),
                            args);
            return new Claim(
                    b.name(),
                    args.path(b.parameter()).textValue(),
                    hash(json.write(details)),
                    target.contract() != null && target.contract().has("cwJoint"));
        }
    }

    record Ticket(
            UUID id,
            String project,
            String agent,
            long version,
            UUID release,
            String client,
            String requester,
            Instant until,
            String inputHash,
            long revision,
            List<Claim> claims,
            int required,
            State state,
            Instant created,
            Instant expires,
            List<Vote> votes) {
        boolean requestedBy(Actor a) {
            return project.equals(a.project())
                    && client.equals(a.client())
                    && requester.equals(a.user());
        }

        void requireReviewer(Actor a) {
            a.requireToolReviewer();
            if (!project.equals(a.project()) || requester.equals(a.user())) throw Fault.forbidden();
            for (var c : claims) {
                if (c.joint) a.own();
                if (!a.canReview(agent, c.tool, c.object)) throw Fault.forbidden();
            }
        }

        Receipt receipt() {
            List<Note> decisions = votes.stream().map(Vote::note).toList();
            return new Receipt(
                    id,
                    version,
                    agent,
                    release,
                    requester,
                    state,
                    required,
                    decisions.stream().filter(v -> v.action() == Action.APPROVE).count(),
                    claims.stream().map(c -> new Resource(c.tool, c.object)).toList(),
                    expires,
                    created,
                    decisions.stream().map(Note::reviewer).toList(),
                    decisions);
        }
    }

    /** JSON object field order is not part of the run idempotency contract. */
    static String fingerprint(Json json, UUID id, Run.Input input) {
        return hash(
                json.write(
                        Arrays.asList(
                                id,
                                input.message(),
                                input.conversationId(),
                                input.inputs() == null ? null : new TreeMap<>(input.inputs()))));
    }

    private static String hash(String value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
