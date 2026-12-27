package io.cloudweave.context;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TermOverlapTest {
    @Test
    void minimumCountsUniqueTermsAndKeepsLegacyDefaults() {
        assertTrue(TermOverlap.query("手机丢失", null).similarity("手机套餐") > 0);
        var strict = TermOverlap.query("手机丢失 手机", 2);
        assertEquals(0, strict.similarity("手机 手机 套餐"));
        assertEquals(0, strict.similarity("!"));
        assertTrue(strict.similarity("手机丢失后挂失") > 0);
        assertEquals(0, TermOverlap.query("!!!", 1).similarity("手机"));
    }

    @Test
    void shortExactCodeNeedsOneTermPolicy() {
        assertEquals(1, TermOverlap.query("WO107", 1).similarity("wo107"));
        assertEquals(0, TermOverlap.query("WO107", 2).similarity("wo107"));
    }
}
