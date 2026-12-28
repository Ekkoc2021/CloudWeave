package io.cloudweave.runtime;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.*;

import org.junit.jupiter.api.Test;

class QualityJudgeTest {
    @Test
    void predictionsMustBeSingleBoundedJsonArray() {
        var json = new Json(new ObjectMapper());
        String good = json.write(new String[] {"x,y", "x,y", "", ""});
        assertEquals(good, QualityJudge.normalize(good, json));
        assertThrows(Fault.class, () -> QualityJudge.normalize(good + "[]", json));
        assertThrows(Fault.class, () -> QualityJudge.normalize("[false,0,0,null]", json));
        assertThrows(Fault.class, () -> QualityJudge.normalize("[]", json));
    }
}
