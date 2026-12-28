package io.cloudweave.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

class GradeReplayTest {
    @Test
    void realTopCandidatesDoNotGuaranteeAgreementWithReference() throws Exception {
        var json = new ObjectMapper();
        try (var input = getClass().getResourceAsStream("/evaluation/38-digits.json")) {
            assertNotNull(input);
            var data = json.readTree(input);
            assertTrue(data.path("synthetic").asBoolean());
            double[] expected = {1, .636721456, .200000028, .210897099};
            var rows = data.path("rows");
            assertEquals(expected.length, rows.size());
            int disagreements = 0;
            for (int i = 0; i < rows.size(); i++) {
                var sample = rows.get(i);
                double weighted = GradeMath.fromCompletion(sample.toString()).score();
                assertEquals(expected[i], weighted, 1e-7);
                var digit = sample.at("/choices/0/message/content").asInt();
                if (data.path("rubric").get(i).asInt() != digit) disagreements++;
            }
            assertEquals(1, disagreements);
        }
    }
}
