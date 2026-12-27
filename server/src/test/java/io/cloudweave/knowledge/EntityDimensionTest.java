package io.cloudweave.knowledge;

import static io.cloudweave.knowledge.EvidenceGate.Reason.*;

import static org.junit.jupiter.api.Assertions.*;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;

import java.util.*;

class EntityDimensionTest {
    private final List<List<String>> stores = List.of(List.of("西城", "西区店"), List.of("北城", "北区店"));
    private final EntityDimension shop =
            new EntityDimension("门店", false, List.of("门店", "营业厅"), stores);
    private final EntityDimension product =
            new EntityDimension(
                    "产品", true, List.of(), List.of(List.of("R15", "出行卡"), List.of("R16")));

    private static EvidenceGate gate(String q, EntityDimension... dimensions) {
        return new EvidenceGate(
                new EvidencePolicy(false, 0, false, List.of(), List.of(dimensions)), q);
    }

    @Test
    void bindsAliasesAndRejectsWrongMissingOrMixedBodies() {
        var query = gate("北城门店营业时间？", shop);
        assertEquals(ACCEPT, query.check("北区店即北城店，每天九点营业"));
        assertEquals(ENTITY_MISMATCH, query.check("西城门店营业时间是九点"));
        assertEquals(ENTITY_MISMATCH, query.check("营业时间是九点"));
        assertEquals(AMBIGUOUS_ENTITY, query.check("北城搬迁，西城营业时间不变"));
        assertEquals(AMBIGUOUS_ENTITY, gate("北城和西城", shop).check("北区店营业时间"));
    }

    @Test
    void triggerAndRequiredModesAreDifferent() {
        assertEquals(UNKNOWN_ENTITY, gate("东城营业厅", shop).check("西城营业厅"));
        assertEquals(ACCEPT, gate("如何复机", shop).check("客户经理提供复机服务"));
        assertEquals(UNKNOWN_ENTITY, gate("如何复机", product).check("R15 可复机"));
        assertEquals(UNKNOWN_ENTITY, gate("R150", product).check("出行卡"));
    }

    @Test
    void allDimensionsMustAgreeAfterNormalization() {
        var query = gate("北区店 Ｒ１５", shop, product);
        assertEquals(ACCEPT, query.check("北城可申请出行卡"));
        assertEquals(ENTITY_MISMATCH, query.check("北城 R16"));
        assertEquals(ENTITY_MISMATCH, query.check("R15"));
    }

    @Test
    void rejectAliasCollisionsAndFreezeUserInput() {
        assertThrows(
                Fault.class,
                () ->
                        new EntityDimension(
                                "门店", false, null, List.of(List.of("A1"), List.of("Ａ１"))));
        assertThrows(Fault.class, () -> new EntityDimension("门店", true, List.of("门店"), stores));
        assertThrows(Fault.class, () -> gate("北城", shop, shop));
        assertThrows(
                Fault.class,
                () ->
                        new EntityDimension(
                                "门店", false, null, Collections.nCopies(65, List.of("北城"))));
        var mutable = new ArrayList<>(stores);
        var dimension = new EntityDimension("营业点", true, null, mutable);
        mutable.clear();
        assertEquals(2, dimension.values().size());
    }
}
