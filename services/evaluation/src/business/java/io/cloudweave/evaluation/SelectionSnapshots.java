package io.cloudweave.evaluation;

import io.cloudweave.knowledge.RetrievalProfile;
import io.cloudweave.model.ModelProfile;
import io.cloudweave.registry.RegistryPort;

import io.cloudweave.assessment.UsageEvidence;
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
    private final RegistryPort registry;
    private final UsageEvidence evidence;

    CatalogSelectionSnapshots(RegistryPort registry, UsageEvidence evidence) {
        this.registry = registry;
        this.evidence = evidence;
    }

    @Override
    public Data read(
            EvaluationContext context, List<UUID> releases, Set<UUID> runs, boolean reranking) {
        var specs = releases.stream().map(context.releases()::get).toList();
        var refs = specs.stream().map(s -> s.modelRef()).distinct().toList();
        var models =
                registry.resolveAll(context.actor(), RegistryPort.Kind.MODEL, refs, ModelProfile.class);
        Map<String, RetrievalProfile> profiles = Map.of();
        if (reranking) {
            var retrieval = specs.stream().map(s -> s.retrievalRef()).distinct().toList();
            profiles =
                    registry.resolveAll(
                            context.actor(),
                            RegistryPort.Kind.RETRIEVAL,
                            retrieval,
                            RetrievalProfile.class);
        }
        Map<UUID, List<Charge>> charges = new HashMap<>();
        var ids = List.copyOf(runs);
        for (int offset = 0; offset < ids.size(); offset += UsageEvidence.MAX_BATCH) {
            var group = Set.copyOf(ids.subList(offset, Math.min(offset + UsageEvidence.MAX_BATCH, ids.size())));
            for (var row : evidence.read(context.actor(), group)) {
                if (!group.contains(row.run())) throw new IllegalStateException("Unexpected pricing evidence");
                var price = new Charge(row.run(), row.model(), row.revision(), row.inputRate(), row.outputRate(),
                        row.cost(), row.reported(), row.chat(), row.clean());
                charges.computeIfAbsent(row.run(), k -> new ArrayList<>()).add(price);
            }
        }
        return new Data(models, profiles, charges);
    }
}
