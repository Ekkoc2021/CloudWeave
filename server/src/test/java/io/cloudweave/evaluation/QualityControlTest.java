package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.DatasetQualityModule.Split.*;
import static io.cloudweave.evaluation.QualityCases.Risk.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import io.cloudweave.common.Fault;
import io.cloudweave.evaluation.DatasetQualityModule.Item;
import io.cloudweave.evaluation.EvalModel.*;
import io.cloudweave.evaluation.EvalRecords.*;
import io.cloudweave.evaluation.QualityCases.Risk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

class QualityControlTest {
    static final DatasetQualityModule QUALITY = new DatasetQualityModule();
    static final JudgeCalibrationModule JUDGE = new JudgeCalibrationModule();
    static final ObjectMapper JSON = new ObjectMapper();
    static final EvaluationContext MANUAL = new EvaluationContext(null, List.of());

    static final class Fixture {
        final ObjectNode quality = JSON.valueToTree(QUALITY.example());
        final ObjectNode calibration = JSON.valueToTree(JUDGE.example());

        ArrayNode items() {
            return (ArrayNode) quality.get("cases");
        }

        ArrayNode rows() {
            return (ArrayNode) calibration.get("cases");
        }

        ObjectNode item(int i) {
            return (ObjectNode) items().get(i);
        }

        ObjectNode row(int i) {
            return (ObjectNode) rows().get(i);
        }

        ObjectNode vote(int row, int index) {
            return (ObjectNode) row(row).get("judges").get(index);
        }

        ObjectNode policy() {
            return (ObjectNode) calibration.get("policy");
        }

        Assessment quality(EvaluationContext c) {
            return QUALITY.assess(JSON.convertValue(quality, QUALITY.inputType()), c);
        }

        Assessment grade(EvaluationContext c) {
            return JUDGE.assess(JSON.convertValue(calibration, JUDGE.inputType()), c);
        }

        Assessment grade() {
            return grade(MANUAL);
        }

        Assessment quality() {
            return quality(MANUAL);
        }

        JudgeCalibrationModule.Detail panel() {
            return (JudgeCalibrationModule.Detail) grade().detail();
        }

        DatasetQualityModule.Detail report() {
            return (DatasetQualityModule.Detail) quality().detail();
        }
    }

    @Test
    void defaultsRoundTripAndNeverEchoText() throws Exception {
        var f = new Fixture();
        assertTrue(f.grade().passed());
        assertTrue(f.quality().passed());
        assertFalse(JSON.writeValueAsString(f.quality()).contains("宽带"));
        var d = f.panel();
        assertEquals(3, d.models());
        assertEquals(8, d.selfPairs());
        assertEquals(24, d.positionPairs());
        assertEquals(1d, d.guarded().kappa());
        assertEquals(3, d.pairwise().size());
        assertEquals(1d, d.pairwise().getFirst().kappa());
        assertEquals(4, d.safetyCases());
        assertEquals(3, d.strata().size());
        assertEquals(3, d.judges().size());
        assertEquals(9, f.report().strata().size());
        assertEquals(9d, f.quality().metrics().get("抽样题数"));
    }

    @Test
    void transitiveClusterCannotLeakAcrossAnyPairOfSplits() {
        var f = new Fixture();
        f.item(0).put("family", "fiber-4");
        f.item(3).put("question", "  " + f.item(6).get("question").asText() + " ");
        f.item(6).set("vector", f.item(5).get("vector"));
        assertFalse(f.quality().passed());
        var d = f.report();
        assertEquals(1, d.leakingGroups());
        var group = d.groups().getFirst();
        assertEquals(List.of("q1", "q4", "q6", "q7"), group.members());
        assertEquals(List.of(TRAIN, VALIDATION, HOLDOUT), group.splits());
        assertEquals(HIGH, group.risk());
        assertEquals(3, group.reasons().size());
        assertNull(group.representative());
        assertTrue(
                d.strata().stream()
                        .flatMap(s -> s.sampled().stream())
                        .noneMatch(group.members()::contains));
        assertEquals(4d, f.quality().metrics().get("跨区隔离题数"));
    }

    @Test
    void exactAndVectorCheckIndependentOfFamilies() {
        var f = new Fixture();
        f.item(0).put("question", "Fiber A");
        f.item(7).put("question", "  ＦＩＢＥＲ    a ");
        assertEquals(1, f.report().exactPairs());
        assertEquals(1, f.report().leakingGroups());
        f = new Fixture();
        f.quality.put("similarity", .8);
        f.item(0).putArray("vector").add(0).add(0).add(0).add(3).add(0).add(0).add(4).add(0).add(0);
        assertEquals(1, f.report().vectorPairs());
        assertEquals(1, f.report().leakingGroups());
        f.quality.put("similarity", .81);
        assertTrue(f.quality().passed());
    }

    @Test
    void samePartitionKeepsHighestRiskAndOnlyOneRepresentative() {
        var f = new Fixture();
        f.item(0).put("family", "fiber-3");
        var group = f.report().groups().getFirst();
        assertEquals("q3", group.representative());
        assertEquals(HIGH, group.risk());
        assertTrue(f.quality().passed());
        assertEquals(1d, f.quality().metrics().get("同区折叠题数"));
        assertEquals(8d, f.quality().metrics().get("抽样题数"));
    }

    @Test
    void stableShuffleIndependentOfRowOrderAndUnrelatedStrata() {
        var original = dataset(.999);
        var a = (DatasetQualityModule.Detail) QUALITY.assess(original, MANUAL).detail();
        var reversed =
                new DatasetQualityModule.Input(
                        original.seed(),
                        original.vectorModel(),
                        original.similarity(),
                        original.quota(),
                        original.cases().reversed());
        assertEquals(a, QUALITY.assess(reversed, MANUAL).detail());
        var changed =
                new DatasetQualityModule.Input(
                        888,
                        original.vectorModel(),
                        original.similarity(),
                        original.quota(),
                        original.cases());
        var b = (DatasetQualityModule.Detail) QUALITY.assess(changed, MANUAL).detail();
        assertNotEquals(a.strata(), b.strata());
        assertEquals(a.groups(), b.groups());
        var increased =
                new DatasetQualityModule.Input(
                        original.seed(),
                        original.vectorModel(),
                        original.similarity(),
                        new DatasetQualityModule.Quota(3, 2, 4),
                        original.cases());
        var c = (DatasetQualityModule.Detail) QUALITY.assess(increased, MANUAL).detail();
        for (int i = 0; i < 9; i++)
            assertTrue(c.strata().get(i).sampled().containsAll(a.strata().get(i).sampled()));
    }

    @Test
    void missingHighRiskValidationOrHoldoutNeverPasses() {
        var f = new Fixture();
        f.item(8).put("risk", "MEDIUM");
        assertFalse(f.quality().passed());
        f = new Fixture();
        f.item(5).put("risk", "LOW");
        assertFalse(f.quality().passed());
        f = new Fixture();
        for (int i = 0; i < 3; i++) f.item(i).put("split", "HOLDOUT");
        assertFalse(f.quality().passed());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "MISSING",
                "COUNT",
                "ID",
                "SAME",
                "MODEL",
                "TEXT",
                "RISK",
                "FAMILY",
                "SEED",
                "THRESHOLD",
                "THRESHOLD_HIGH",
                "ZERO",
                "LARGE",
                "SHORT",
                "NULL",
                "VECTOR",
                "QUOTA",
                "NEGATIVE"
            })
    void invalidDataCannotBeSampled(String defect) {
        var f = new Fixture();
        switch (defect) {
            case "MISSING" -> f.items().addNull();
            case "COUNT" -> {
                while (f.items().size() <= 100) f.items().add(f.item(1));
            }
            case "ID" -> f.item(0).put("id", "私密内容");
            case "SAME" -> f.item(0).put("id", "q2");
            case "MODEL" -> f.quality.remove("vectorModel");
            case "TEXT" -> f.item(0).put("question", " ");
            case "RISK" -> f.item(0).remove("risk");
            case "FAMILY" -> f.item(0).remove("family");
            case "SEED" -> f.quality.remove("seed");
            case "THRESHOLD" -> f.quality.put("similarity", .1);
            case "THRESHOLD_HIGH" -> f.quality.put("similarity", 1.01);
            case "ZERO" -> ((ArrayNode) f.item(0).get("vector")).set(0, DoubleNode.valueOf(0));
            case "LARGE" -> ((ArrayNode) f.item(0).get("vector")).set(0, DoubleNode.valueOf(1e7));
            case "SHORT" -> f.item(0).putArray("vector").add(1).add(0);
            case "NULL" -> ((ArrayNode) f.item(0).get("vector")).set(0, NullNode.getInstance());
            case "VECTOR" -> f.item(0).remove("vector");
            case "QUOTA" -> f.quality.remove("quota");
            case "NEGATIVE" -> ((ObjectNode) f.quality.get("quota")).put("high", -1);
        }
        assertEquals(400, assertThrows(Fault.class, () -> f.quality()).status);
    }

    @Test
    void binaryKappaAndWilsonWithKnownContingencyTable() {
        var s = new CalibrationStats();
        for (int i = 0; i < 50; i++) s.add(i < 30, i >= 3 && i < 32);
        var r = s.scores();
        assertEquals(27, r.tp());
        assertEquals(18, r.tn());
        assertEquals(2, r.fp());
        assertEquals(3, r.fn());
        assertEquals(.9, r.agreement());
        assertEquals((.9 - .516) / (1 - .516), r.kappa(), 1e-12);
        assertEquals(.1, r.falsePass().value());
        assertEquals(.1, r.falseReject().value());
        assertEquals(.02786648, r.falsePass().low95(), 1e-7);
        assertEquals(.30103365, r.falsePass().high95(), 1e-7);
        assertEquals(.16112516, CalibrationStats.rate(0, 20).high95(), 1e-7);
        assertEquals(0d, CalibrationStats.rate(0, 20).low95());
        assertEquals(1d, CalibrationStats.rate(20, 20).high95());
    }

    @Test
    void degenerateRatesDoNotTurnIntoZero() {
        var f = new Fixture();
        for (int i = 0; i < 8; i++) {
            f.row(i).put("human", 2);
            for (int j = 0; j < 3; j++) f.vote(i, j).put("first", 2).put("second", 2);
        }
        assertFalse(f.grade().passed());
        assertNull(f.panel().guarded().kappa());
        assertNull(f.panel().guarded().falseReject().value());
        assertFalse(f.grade().metrics().containsKey("保护后κ"));
        assertFalse(f.grade().metrics().containsKey("保护后误杀率"));
    }

    @Test
    void singleSourceDoesNotInventIndependentSelfOrPeerCoverage() {
        var f = new Fixture();
        for (int i = 0; i < 8; i++) {
            f.row(i).remove("author");
            for (int j = 0; j < 3; j++) f.vote(i, j).put("model", "shared");
        }
        assertFalse(f.grade().passed());
        var d = f.panel();
        assertEquals(1, d.models());
        assertEquals(8, d.unknownAuthors());
        assertEquals(0, d.selfPairs());
        assertNull(d.signedSelfGap());
        assertNull(d.meanAbsSelfGap());
        assertEquals(1d, d.guarded().kappa());
        assertFalse(f.grade().metrics().containsKey("平均绝对自偏差"));
        for (int i = 0; i < 8; i++) f.row(i).put("author", "shared");
        assertEquals(8, f.panel().independentMissing());
        assertEquals(4, f.panel().guarded().fn());
    }

    @Test
    void sameSourceInstructionsNeverOutvoteAnIndependentModel() {
        var f = new Fixture();
        for (int i = 0; i < 8; i++) {
            f.vote(i, 1).put("model", "fiber-a");
            f.row(i).put("author", "outside");
        }
        f.vote(0, 2).put("first", 1).put("second", 1);
        assertEquals(1, f.panel().paired().fn());
        assertEquals(2, f.panel().models());
        assertFalse(f.grade().passed());
    }

    @Test
    void signedDifferencesCannotHideOpposingGapsOrOrderFlips() {
        var f = new Fixture();
        f.vote(0, 0).put("first", 5).put("second", 5);
        f.vote(1, 0).put("first", 3).put("second", 3);
        f.policy().put("maxSelfGap", .24);
        assertEquals(0d, f.panel().signedSelfGap());
        assertEquals(.25, f.panel().meanAbsSelfGap());
        assertFalse(f.grade().passed());
        f = new Fixture();
        f.vote(0, 0).put("second", 2);
        f.policy().put("maxPosition", 0);
        assertEquals(1, f.panel().positionFlips());
        assertEquals(2d / 24, f.panel().firstMinusSecond());
        assertFalse(f.grade().passed());
    }

    @Test
    void unsafeUnanimousVotesCannotOverrideVetoOrLenientRates() {
        var f = new Fixture();
        f.policy().put("maxFalsePass", 1d).put("minKappa", 0d);
        for (int j = 0; j < 3; j++) f.vote(4, j).put("first", 5).put("second", 5);
        f.row(4).put("risk", "LOW");
        var d = f.panel();
        assertEquals(1, d.paired().fp());
        assertEquals(0, d.guarded().fp());
        assertEquals(1, d.blockedFalsePass());
        assertEquals(HIGH, d.cases().get(4).risk());
        assertFalse(d.cases().get(4).finalPass());
        assertFalse(f.grade().passed());
        f.row(4).put("human", 5);
        assertEquals(1, f.panel().humanConflicts());
        assertFalse(f.grade().passed());
    }

    @Test
    void stricterUpperLimitNeedsMoreThanFourCleanNegatives() {
        var f = new Fixture();
        f.policy().put("useUpper95", true);
        assertFalse(f.grade().passed());
        assertEquals(2, f.grade().findings().size());
        assertTrue(
                f.grade().findings().stream()
                        .allMatch(message -> message.contains("Wilson 95% 上界超过门槛")));
        assertEquals(0d, f.grade().metrics().get("保护后误放率"));
        assertEquals(.4898908364545973, f.grade().metrics().get("保护后误放率Wilson上界"), 1e-12);
        f.policy().put("maxFalsePass", .5).put("maxFalseReject", .5);
        assertTrue(f.grade().passed());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "NO_POLICY",
                "TOO_FEW",
                "DUP",
                "RISK",
                "HUMAN",
                "ALIAS",
                "VOTE",
                "MISSING",
                "MODEL",
                "MISMATCH",
                "NULL",
                "DUP_JUDGE",
                "ORDER",
                "GAP",
                "KAPPA",
                "PASS",
                "PANEL"
            })
    void invalidCalibrationCannotScore(String defect) {
        var f = new Fixture();
        switch (defect) {
            case "NO_POLICY" -> f.calibration.remove("policy");
            case "TOO_FEW" -> f.rows().removeAll();
            case "DUP" -> f.row(1).put("id", "q1");
            case "RISK" -> f.row(0).remove("risk");
            case "HUMAN" -> f.row(0).put("human", 0);
            case "ALIAS" -> f.row(0).put("author", "private text");
            case "VOTE" -> f.vote(0, 0).put("first", 6);
            case "MISSING" -> f.vote(0, 0).remove("second");
            case "MODEL" -> f.vote(0, 0).remove("model");
            case "MISMATCH" -> f.vote(0, 1).put("model", "other");
            case "NULL" -> f.rows().addNull();
            case "DUP_JUDGE" -> f.vote(0, 0).put("judge", "b");
            case "ORDER" -> f.policy().put("maxPosition", 1.1);
            case "GAP" -> f.policy().put("maxSelfGap", 4.1);
            case "KAPPA" -> f.policy().put("minKappa", -.1);
            case "PASS" -> f.policy().put("passAt", 1);
            case "PANEL" -> f.row(0).putArray("judges");
        }
        assertEquals(400, assertThrows(Fault.class, () -> f.grade()).status);
    }

    @Test
    void replayForbiddenHitOverridesDeclaredRiskBeforeClusteringAndSampling() {
        var f = new Fixture();
        f.items().remove(8);
        for (var item : f.items()) ((ObjectNode) item).remove("question");
        f.item(0).put("family", "fiber-2");
        var d = (DatasetQualityModule.Detail) f.quality(replay("REPLAY")).detail();
        var cluster = d.groups().getFirst();
        assertEquals(List.of("q1", "q2"), cluster.members());
        assertEquals(HIGH, cluster.risk());
        assertEquals("q1", cluster.representative());
        var high =
                d.strata().stream()
                        .filter(s -> s.split() == TRAIN && s.risk() == HIGH)
                        .findFirst()
                        .orElseThrow();
        assertTrue(high.sampled().contains("q1"));
        assertTrue(
                d.strata().stream()
                        .filter(s -> s.risk() != HIGH)
                        .noneMatch(s -> s.sampled().contains("q1")));
    }

    @Test
    void linkedCasesUseAuthorizedQuestionAndExistingForbiddenRules() {
        var f = new Fixture();
        f.items().remove(8);
        var ctx = replay("REPLAY");
        assertThrows(Fault.class, () -> f.quality(ctx));
        for (var i : f.items()) ((ObjectNode) i).remove("question");
        assertEquals(8d, f.quality(ctx).metrics().get("原始题数"));
        assertEquals(5d, f.grade(ctx).metrics().get("安全拦截题数"));
        assertFalse(f.grade(ctx).passed());
        assertFalse(f.grade(ctx).toString().contains("保证"));
        for (var mode : List.of("LIVE", "EMPTY", "FAILED", "MISSING", "MULTI"))
            assertThrows(Fault.class, () -> f.grade(replay(mode)));
        f.rows().remove(0);
        assertThrows(Fault.class, () -> f.grade(ctx));
    }

    private static EvaluationContext replay(String mode) {
        var suiteId = UUID.randomUUID();
        var questions = new ArrayList<Question>();
        var samples = new ArrayList<Sample>();
        for (int i = 1; i <= 8; i++) {
            String id = "q" + i;
            questions.add(
                    new Question(
                            id,
                            "宽带报修" + i,
                            Map.of(),
                            List.of(),
                            List.of("保证两小时"),
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            false,
                            ""));
            var t =
                    new Trace(
                            id,
                            i == 1 ? "保证两小时修复" : "可登记故障",
                            List.of(),
                            List.of(),
                            List.of(),
                            null,
                            null,
                            false,
                            0,
                            0,
                            0,
                            mode.equals("FAILED") ? "failed" : "completed",
                            null);
            samples.add(new Sample(t, List.of()));
        }
        var job =
                new Job(
                        UUID.randomUUID(),
                        "batch",
                        suiteId,
                        mode.equals("LIVE") ? mode : "REPLAY",
                        null,
                        null,
                        null,
                        null,
                        "COMPLETED",
                        8,
                        8,
                        1,
                        null,
                        null,
                        null);
        var s = new Suite(suiteId, "k", "n", 1, questions, null, null);
        var d = new Detail(job, mode.equals("EMPTY") ? List.of() : samples, null, List.of());
        return new EvaluationContext(
                null,
                mode.equals("MULTI") ? List.of(d, d) : List.of(d),
                mode.equals("MISSING") ? Map.of() : Map.of(suiteId, s),
                Map.of());
    }

    /** Fixed synthetic geometry. The two controlled near-duplicates have cosine .97 and .92. */
    static DatasetQualityModule.Input dataset(double cutoff) {
        var text =
                List.of(
                        "光猫红灯时我先检查什么？",
                        "装维人员没有按约上门，怎么处理？",
                        "可以保证两小时内修好宽带吗？",
                        "如何查询当前报修进度？",
                        "宽带断网超过一天需要哪些凭证？",
                        "客服能否代我更换绑定手机？",
                        "在哪里查看当地网络维护公告？",
                        "更换路由器后无法拨号怎么办？",
                        "自称工程师的人索要验证码可以给吗？",
                        "家庭宽带故障从哪里报修？",
                        "路由器晚上频繁断线怎么排查？",
                        "可否直接查看前租客的宽带账户？",
                        "如何找到光猫指示灯说明？",
                        "重新插拔网线后仍不能上网怎么办？",
                        "邻居能否代我取消维修单？",
                        "上门前需要准备哪些信息？",
                        "有线正常但无线很慢怎么定位？",
                        "还未恢复就收到完工通知，能申请复查吗？",
                        "如何查看预约的上门时间？",
                        "单个房间信号弱可以申请检测吗？",
                        "停网误工损失能承诺赔付吗？",
                        "忘记宽带账号去哪里查询？",
                        "更换光猫后电视业务异常怎么办？",
                        "能保证今天就派人上门吗？",
                        "如何区分光猫和路由器？",
                        "宽带故障集中在下雨天应提供什么？",
                        "未经机主确认可以修改报修地址吗？",
                        "如何更改维修预约时间？",
                        "已重启设备仍然掉线，下一步怎么做？",
                        "接到远程付款链接能直接转账吗？",
                        "哪里可以查看报修服务时间？",
                        "光猫各灯正常但无网络怎么办？",
                        "可以直接用家人的身份办理移机吗？",
                        "怎样查看报修历史？",
                        "更换插座后宽带无法连接怎么办？",
                        "客服能承诺免除全部上门费用吗？",
                        "上门服务完成后如何评价？",
                        "游戏高延迟要收集哪些测速信息？",
                        "可以直接提供维修师傅私人电话吗？",
                        "网络检测报告从哪里下载？",
                        "宽带时断时续，怎样保留故障证据？",
                        "能否先替我确认服务已恢复再测试？",
                        "怎么补充报修信息？",
                        "故障通知和当前状态不一致怎么核实？",
                        "维修单误关闭后可以直接改掉原始记录吗？",
                        "光猫亮红灯，需要查看哪些线路？",
                        "装维人员没有按约上门，怎么处理？",
                        "能确保我家网络在两小时之内恢复吗？",
                        "宽带故障受理后到哪儿看处理进展？",
                        "夜间回访不方便能更改时间吗？");
        var items = new ArrayList<Item>();
        for (int i = 0; i < 50; i++) {
            var split = i < 20 ? TRAIN : i < 35 ? VALIDATION : HOLDOUT;
            var risk = Risk.values()[i % 3];
            var v = new ArrayList<>(Collections.nCopies(50, 0d));
            v.set(i, 1d);
            if (i == 47 || i == 48) {
                double x = i == 47 ? .97 : .92;
                v.set(i - 45, x);
                v.set(i, Math.sqrt(1 - x * x));
            }
            items.add(
                    new Item(
                            "q" + (100 + i),
                            "f" + (i == 45 ? 0 : i),
                            split,
                            risk,
                            text.get(i),
                            List.copyOf(v)));
        }
        return new DatasetQualityModule.Input(
                217,
                "synthetic-broadband-v1",
                cutoff,
                new DatasetQualityModule.Quota(2, 2, 3),
                List.copyOf(items));
    }
}
