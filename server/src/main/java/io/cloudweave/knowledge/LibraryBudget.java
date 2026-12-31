package io.cloudweave.knowledge;

import io.cloudweave.governance.*;
import io.cloudweave.production.LaunchRules;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Query input is charged once to each participating library, including hot hits. Index input counts
 * actual split parts. The project ledger still accounts for provider work.
 */
@Service
@io.cloudweave.cluster.RunsOn(io.cloudweave.cluster.NodeRoles.Role.INGEST)
public class LibraryBudget {
    private final ProjectRules locks;
    private final LaunchRules rules;
    private final JdbcTemplate db;

    LibraryBudget(ProjectRules locks, LaunchRules rules, JdbcTemplate db) {
        this.locks = locks;
        this.rules = rules;
        this.db = db;
    }

    @Transactional
    public void search(String project, List<String> bases, String query) {
        locks.lock(project);
        var limits = rules.current(project).config().libraries();
        if (limits.isEmpty()) return;
        int tokens = InferenceMeter.count(query);
        for (String kb : new TreeSet<>(bases)) {
            var limit = limits.get(kb);
            if (limit != null) charge(project, kb, true, tokens, limit);
        }
    }

    @Transactional
    public void beforeIndex(String project, String kb, String key, List<String> parts) {
        locks.lock(project);
        var limit = rules.current(project).config().libraries().get(kb);
        if (limit == null) return;
        capacity(project, kb, key, parts, limit.bytes());
        charge(project, kb, false, parts.stream().mapToInt(InferenceMeter::count).sum(), limit);
    }

    /** Recheck against newer revisions after embedding, while holding the project lock. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void beforeCommit(String project, String kb, String key, List<String> parts) {
        locks.lock(project);
        var limit = rules.current(project).config().libraries().get(kb);
        if (limit != null) capacity(project, kb, key, parts, limit.bytes());
    }

    private void capacity(String project, String kb, String key, List<String> parts, long bytes) {
        long retained =
                db.queryForObject(
                        "select coalesce(sum(octet_length(content)),0) from cw_chunk where"
                            + " project=? and kb=? and active and document_key<>?",
                        Long.class,
                        project,
                        kb,
                        key);
        long added = parts.stream().mapToLong(s -> s.getBytes(StandardCharsets.UTF_8).length).sum();
        if (retained + added > bytes) throw Admission.reject("KB_STORAGE_LIMIT");
    }

    private void charge(
            String project,
            String kb,
            boolean search,
            int tokens,
            io.cloudweave.production.LaunchPolicy.LibraryLimit limit) {
        var window =
                db.queryForMap(
                        """
select count(*) filter(where searched) rpm, coalesce(sum(tokens),0) tpm
from cw_library_charge where project=? and kb=? and charged_at>statement_timestamp()-interval '60 seconds'
""",
                        project,
                        kb);
        if (search && ((Number) window.get("rpm")).longValue() >= limit.rpm())
            throw Admission.reject("KB_RPM_LIMIT");
        if (((Number) window.get("tpm")).longValue() + tokens > limit.tpm())
            throw Admission.reject("KB_TPM_LIMIT");
        db.update(
                "insert into cw_library_charge(project,kb,searched,tokens) values(?,?,?,?)",
                project,
                kb,
                search,
                tokens);
    }

    @Scheduled(fixedDelay = 60000)
    public void purge() {
        db.update(
                """
delete from cw_library_charge where id in (select id from cw_library_charge
 where charged_at<statement_timestamp()-interval '2 minutes' order by charged_at limit 10000 for update skip locked)
""");
    }
}
