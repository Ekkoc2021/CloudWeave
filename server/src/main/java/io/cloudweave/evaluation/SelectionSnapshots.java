package io.cloudweave.evaluation;

import io.cloudweave.knowledge.RetrievalProfile;
import io.cloudweave.model.ModelProfile;
import io.cloudweave.registry.Registry;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Read only pinned profiles and the usage rows of targets in the caller's authorized batches. */
interface SelectionSnapshots {
    record Charge(
            UUID run,
            String model,
            long revision,
            long inputRate,
            long outputRate,
            long cost,
            boolean reported,
            boolean chat,
            boolean clean) {}

    record Data(
            Map<String, ModelProfile> models,
            Map<String, RetrievalProfile> retrieval,
            Map<UUID, List<Charge>> charges) {}

    Data read(EvaluationContext context, List<UUID> releases, Set<UUID> runs, boolean reranking);
}

@Component
final class CatalogSelectionSnapshots implements SelectionSnapshots {
    private final Registry registry;
    private final JdbcTemplate db;

    CatalogSelectionSnapshots(Registry registry, JdbcTemplate db) {
        this.registry = registry;
        this.db = db;
    }

    @Override
    public Data read(
            EvaluationContext context, List<UUID> releases, Set<UUID> runs, boolean reranking) {
        var specs = releases.stream().map(context.releases()::get).toList();
        var refs = specs.stream().map(s -> s.modelRef()).distinct().toList();
        var models =
                registry.resolveAll(context.actor(), Registry.Kind.MODEL, refs, ModelProfile.class);
        Map<String, RetrievalProfile> profiles = Map.of();
        if (reranking) {
            var retrieval = specs.stream().map(s -> s.retrievalRef()).distinct().toList();
            profiles =
                    registry.resolveAll(
                            context.actor(),
                            Registry.Kind.RETRIEVAL,
                            retrieval,
                            RetrievalProfile.class);
        }
        List<Charge> rows =
                db.query(
                        """
                        select run_id,model,revision,input_rate,output_rate,sum(cost_nano),
                               bool_and(basis='REPORTED'),bool_or(origin='CHAT'),
                               bool_and(decision='ALLOW' and outcome='OK')
                        from cw_usage
                        where project=? and run_id=any(?::uuid[])
                        group by run_id,model,revision,input_rate,output_rate
                        """,
                        (r, n) ->
                                new Charge(
                                        r.getObject(1, UUID.class),
                                        r.getString(2),
                                        r.getLong(3),
                                        r.getLong(4),
                                        r.getLong(5),
                                        r.getLong(6),
                                        r.getBoolean(7),
                                        r.getBoolean(8),
                                        r.getBoolean(9)),
                        context.actor().project(),
                        runs.toArray(UUID[]::new));
        Map<UUID, List<Charge>> charges = new HashMap<>();
        for (var row : rows) charges.computeIfAbsent(row.run(), k -> new ArrayList<>()).add(row);
        return new Data(models, profiles, charges);
    }
}
