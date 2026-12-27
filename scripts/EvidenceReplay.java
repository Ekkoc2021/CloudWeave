package io.cloudweave.knowledge;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Local replay using the actual deployed gate. Input is the synthetic corpus in evidence_eval.py.
 */
public final class EvidenceReplay {
    private record Query(String question, List<String> excerpts) {
        List<EvidenceGate.Reason> evaluate(EvidencePolicy policy) {
            var gate = new EvidenceGate(policy, question);
            return excerpts.stream().map(gate::check).toList();
        }
    }

    private static volatile int checksum;

    public static void main(String[] args) throws Exception {
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var profiles = new LinkedHashMap<String, EvidencePolicy>();
        String line;
        while (!(line = reader.readLine()).isEmpty()) {
            String[] parts = line.split("\t");
            if (parts[0].equals("ENTITY")) {
                var current = Objects.requireNonNull(profiles.get(parts[1]));
                var dimensions = new ArrayList<>(current.entities());
                var values = Arrays.stream(parts).skip(5).map(s -> List.of(s.split(","))).toList();
                dimensions.add(
                        new EntityDimension(
                                parts[2],
                                Boolean.parseBoolean(parts[3]),
                                parts[4].isEmpty() ? List.of() : List.of(parts[4].split(",")),
                                values));
                profiles.put(
                        parts[1],
                        new EvidencePolicy(
                                current.exactIdentifiers(),
                                current.minCoverage(),
                                current.requireTopic(),
                                current.topics(),
                                dimensions));
                continue;
            }
            var groups = Arrays.stream(parts).skip(4).map(t -> List.of(t.split(","))).toList();
            profiles.put(
                    parts[0],
                    parts[0].equals("OFF")
                            ? null
                            : new EvidencePolicy(
                                    Boolean.parseBoolean(parts[1]),
                                    Double.parseDouble(parts[2]),
                                    Boolean.parseBoolean(parts[3]),
                                    groups));
        }
        var queries =
                reader.lines()
                        .map(
                                row -> {
                                    List<String> fields =
                                            Arrays.stream(row.split("\t"))
                                                    .map(
                                                            v ->
                                                                    new String(
                                                                            Base64.getDecoder()
                                                                                    .decode(v),
                                                                            StandardCharsets.UTF_8))
                                                    .toList();
                                    return new Query(
                                            fields.get(0), fields.subList(1, fields.size()));
                                })
                        .toList();
        for (var profile : profiles.entrySet()) {
            for (var q : queries) {
                var result = q.evaluate(profile.getValue());
                System.out.println(
                        profile.getKey()
                                + " "
                                + String.join(",", result.stream().map(Enum::name).toList()));
            }
        }
        // Rotate profile order each round. Each sample times one full pass, excluding output.
        var order = new ArrayList<>(profiles.keySet());
        for (int i = 0; i < 360; i++) {
            Collections.rotate(order, 1);
            for (String name : order) {
                var policy = profiles.get(name);
                int count = 0;
                long start = System.nanoTime();
                for (var q : queries) count += q.evaluate(policy).hashCode();
                long elapsed = System.nanoTime() - start;
                checksum = count;
                if (i >= 160) System.out.println("ns " + name + " " + elapsed);
            }
        }
    }
}
