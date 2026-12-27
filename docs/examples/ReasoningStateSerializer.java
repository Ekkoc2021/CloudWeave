package com.rerag.service.reasoning;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.rerag.service.retrieval.EvidenceHit;

import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.rerag.service.reasoning.ReasoningStateKeys.*;

/**
 * Compatibility probe for rerag's ReasoningGraph on Alibaba Graph Core 1.1.2.2.
 * Pass an instance as the third StateGraph constructor argument.
 * This codec is specific to the current graph state, not a persistent checkpoint format.
 */
public final class ReasoningStateSerializer extends StateSerializer {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_FIELDS = 64;
    private final ObjectMapper json;
    private final Map<String, JavaType> types;

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Assessment.Sufficient.class, name = "sufficient"),
        @JsonSubTypes.Type(value = Assessment.Gap.class, name = "gap"),
        @JsonSubTypes.Type(value = Assessment.Unanswerable.class, name = "unanswerable"),
        @JsonSubTypes.Type(value = Assessment.Conflict.class, name = "conflict")
    })
    private interface AssessmentKind {}

    public ReasoningStateSerializer() {
        super(OverAllState::new);
        json = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .addMixIn(Assessment.class, AssessmentKind.class);
        var factory = json.getTypeFactory();
        var hits = factory.constructCollectionType(List.class, EvidenceHit.class);
        types = Map.of(
                SCOPE, factory.constructType(RequestScope.class),
                SUB_QUESTIONS, factory.constructCollectionType(List.class, SubQuestion.class),
                RETRIEVED_EVIDENCE, hits,
                RETRIEVED_BY_SUB_QUESTION, factory.constructMapType(Map.class,
                        factory.constructType(String.class), hits),
                ASSESSMENTS, factory.constructCollectionType(List.class, Assessment.class),
                ELIGIBLE_EVIDENCE, hits,
                CITATIONS, hits,
                RESULT, factory.constructType(ReasoningResult.class));
    }

    @Override
    public void writeData(Map<String, Object> data, ObjectOutput out) throws IOException {
        if (data.size() > MAX_FIELDS) throw new IOException("Too many state keys");
        out.writeInt(data.size());
        int remaining = MAX_BYTES;
        for (var entry : data.entrySet()) {
            var key = entry.getKey();
            var type = types.get(key);
            var value = entry.getValue();
            if (type == null && !(value instanceof String || value instanceof Boolean
                    || value instanceof Integer || value == null)) {
                throw new IOException("Declare the graph state type for " + key);
            }
            byte[] bytes = type == null ? json.writeValueAsBytes(value)
                    : json.writerFor(type).writeValueAsBytes(value);
            if (bytes.length > remaining) throw new IOException("State size exceeds budget");
            remaining -= bytes.length;
            out.writeUTF(key);
            out.writeInt(bytes.length);
            out.write(bytes);
        }
    }

    @Override
    public Map<String, Object> readData(ObjectInput in) throws IOException {
        int fields = in.readInt();
        if (fields < 0 || fields > MAX_FIELDS) throw new IOException("Invalid state field count");
        Map<String, Object> result = new LinkedHashMap<>();
        int remaining = MAX_BYTES;
        for (int i = 0; i < fields; i++) {
            String key = in.readUTF();
            int size = in.readInt();
            if (size < 0 || size > remaining || result.containsKey(key)) {
                throw new IOException("Invalid state entry");
            }
            remaining -= size;
            byte[] bytes = new byte[size];
            in.readFully(bytes);
            var type = types.get(key);
            Object value = type == null ? json.readValue(bytes, Object.class) : json.readValue(bytes, type);
            if (type == null && !(value instanceof String || value instanceof Boolean
                    || value instanceof Integer || value == null)) {
                throw new IOException("Undeclared graph state type for " + key);
            }
            result.put(key, value);
        }
        return result;
    }
}
