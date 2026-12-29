package io.cloudweave.evaluation;

import static io.cloudweave.evaluation.MediaModule.*;
import static io.cloudweave.evaluation.MediaModule.Source.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.cloudweave.common.Fault;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.*;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioSystem;

class MediaModuleTest {
    static final MediaModule module = new MediaModule();
    static final EvaluationContext empty = new EvaluationContext(null, List.of());
    static final ObjectMapper mapper = new ObjectMapper();

    static Input fixture() {
        return (Input) module.example();
    }

    static Input inputs(Clip... cases) {
        return new Input(0.1, 0.1, 1000, 200, List.of(cases));
    }

    static Clip sample(String visual, String heard, String reply, Long first, Long stopped) {
        return new Clip(
                "青禾南区",
                visual,
                "请改成北区",
                heard,
                fixture().cases().getFirst().entities(),
                reply,
                null,
                0L,
                first,
                2000L,
                stopped);
    }

    static Clip picture(String text, String observed, String term, String answer) {
        return new Clip(
                text,
                observed,
                null,
                null,
                List.of(new Entity(IMAGE, term, null)),
                answer,
                null,
                null,
                null,
                null,
                null);
    }

    static Assessment run(Input input) {
        return module.assess(input, empty);
    }

    static Evidence row(Assessment a) {
        return (Evidence) ((List<?>) a.detail()).getFirst();
    }

    @Test
    void exampleRoundTripAndNoTextInReport() throws Exception {
        var input = mapper.readValue(mapper.writeValueAsBytes(module.example()), Input.class);
        var a = run(input);
        assertTrue(a.passed());
        assertEquals(381L, row(a).firstMs());
        assertEquals(119L, row(a).stopMs());
        assertEquals(2, row(a).supported());
        assertEquals(1, row(a).corrected());
        var json = mapper.writeValueAsString(a);
        for (var term : List.of("南区", "青禾", "北区", "办理", "请改成")) assertFalse(json.contains(term));
    }

    @Test
    void countsCodePointsAndHandlesInsertionsAndEmptyOutput() {
        assertEquals(1, distance("𠮷", "A"));
        assertEquals(3, distance("kitten", "sitting"));
        var a = run(inputs(picture("𠮷区", "", "𠮷", "𠮷")));
        assertFalse(a.passed());
        assertEquals(new Alignment(2, 2, 1d), row(a).visual());
        assertFalse(a.metrics().containsKey("语音字符错误率"));
        var expanded = run(inputs(picture("青", "青禾北区", "青", "青")));
        assertEquals(3d, expanded.metrics().get("图文字符错误率"));
    }

    @Test
    void preservesLatinTokenBoundaries() {
        assertTrue(run(inputs(picture("code WO-21", "CODE WO-21", "WO-21", "ID ＷＯ-２１"))).passed());
        assertFalse(run(inputs(picture("WO-21", "WO-21", "WO-21", "WO-210"))).passed());
    }

    @Test
    void forbidsStaleValueAndMissingRecognition() {
        var conflict = run(inputs(sample("青禾南区", "请改成北区", "青禾南区，青禾北区", 1000L, 2200L)));
        assertFalse(conflict.passed());
        assertEquals(0d, conflict.metrics().get("更正采用率"));
        var good = inputs(sample("青禾南区", "请改成北区", "青禾北区", 1000L, 2200L));
        assertTrue(run(good).passed());
        var bad = inputs(sample("青禾南区", "请改成南区", "青禾北区", 1000L, 2200L));
        var a = run(new Input(1d, 1d, 1000, 200, bad.cases()));
        assertFalse(a.passed());
        assertEquals(.5d, a.metrics().get("实体取证命中率"));
        assertEquals(.2d, a.metrics().get("语音字符错误率"));
    }

    @Test
    void noStopIsAFailureAndNotZeroDelay() {
        var missing = sample("青禾南区", "请改成北区", "青禾北区", 500L, null);
        var a = run(inputs(missing));
        assertFalse(a.passed());
        assertEquals(0d, a.metrics().get("打断达标率"));
        assertFalse(a.metrics().containsKey("已观测停播P95毫秒"));
        var other = sample("青禾南区", "请改成北区", "青禾北区", 600L, 2200L);
        var mixed = run(inputs(missing, other));
        assertEquals(.5d, mixed.metrics().get("打断达标率"));
        assertEquals(200d, mixed.metrics().get("已观测停播P95毫秒"));
    }

    @Test
    void overallMeanAndP95CannotHideOneFailure() {
        var many = new ArrayList<>(Collections.nCopies(19, fixture().cases().getFirst()));
        many.add(sample("青禾东区", "请改成北区", "青禾北区", 1001L, 2201L));
        var a = run(new Input(.1, .1, 1000, 200, many));
        assertFalse(a.passed());
        assertEquals(.0125d, a.metrics().get("图文字符错误率"));
        assertEquals(381d, a.metrics().get("首音P95毫秒"));
        assertEquals(3, a.findings().size());
    }

    @Test
    void rejectsIncompleteOrContradictoryEvidence() {
        for (var clip :
                List.of(
                        sample("青禾南区", null, "青禾北区", 500L, 2100L),
                        sample("青禾南区", "请改成北区", "青禾北区", 2001L, 2200L),
                        sample("青禾南区", "请改成北区", "青禾北区", 500L, 1999L),
                        sample("青禾南区", "请改成北区", "青禾北区", -1L, 2001L),
                        picture("青禾", "青禾", "北区", "北区"),
                        new Clip(
                                null,
                                null,
                                "青禾",
                                "青禾",
                                List.of(new Entity(IMAGE, "青禾", null)),
                                "青禾",
                                null,
                                0L,
                                1L,
                                null,
                                null),
                        new Clip(
                                null,
                                null,
                                "青禾",
                                "青禾",
                                List.of(new Entity(SPEECH, "青禾", "青禾")),
                                "青禾",
                                null,
                                0L,
                                1L,
                                null,
                                null),
                        new Clip(
                                "青禾",
                                "青禾",
                                null,
                                null,
                                List.of(new Entity(IMAGE, "青禾", null)),
                                "青禾",
                                null,
                                0L,
                                1L,
                                null,
                                null))) assertThrows(Fault.class, () -> run(inputs(clip)));
        var many = Collections.nCopies(16, picture("青".repeat(512), "禾".repeat(512), "青", "青"));
        assertThrows(Fault.class, () -> run(new Input(.1, .1, 10, 10, many)));
        assertThrows(Fault.class, () -> run(new Input(Double.NaN, .1, 10, 10, fixture().cases())));
    }

    @Test
    void supportsSpeechOnlyWithoutInterruption() {
        var audio =
                new Clip(
                        null,
                        null,
                        "青禾",
                        "青禾",
                        List.of(new Entity(SPEECH, "青禾", null)),
                        "青禾",
                        null,
                        0L,
                        1L,
                        null,
                        null);
        var a = run(inputs(audio));
        assertTrue(a.passed());
        assertFalse(a.metrics().containsKey("图文字符错误率"));
        assertFalse(a.metrics().containsKey("打断达标率"));
    }

    @Test
    void resolvesOneAuthorizedReplayPerCase() {
        var replay = DialogueModuleTest.replay("REPLAY");
        var c =
                new Clip(
                        "QH73",
                        "QH73",
                        null,
                        null,
                        List.of(new Entity(IMAGE, "QH73", null)),
                        null,
                        "q2",
                        null,
                        null,
                        null,
                        null);
        assertTrue(module.assess(inputs(c), replay).passed());
        assertThrows(Fault.class, () -> module.assess(inputs(c, c), replay));
        assertThrows(Fault.class, () -> module.assess(fixture(), replay));
        assertThrows(
                Fault.class, () -> module.assess(inputs(c), DialogueModuleTest.replay("LIVE")));
        assertThrows(Fault.class, () -> run(inputs(c)));
    }

    @Test
    @EnabledIfSystemProperty(named = "media.fixture", matches = ".+")
    void actualLocalFixture() throws Exception {
        Path p = Path.of(System.getProperty("media.fixture"));
        assertEquals(800, ImageIO.read(p.resolve("card.png").toFile()).getWidth());
        try (var stream = AudioSystem.getAudioInputStream(p.resolve("customer.wav").toFile())) {
            assertEquals(16000f, stream.getFormat().getSampleRate());
            assertEquals(1, stream.getFormat().getChannels());
            assertTrue(stream.getFrameLength() > 0);
        }
        var cut = run(mapper.readValue(p.resolve("input.json").toFile(), Input.class));
        var tail = run(mapper.readValue(p.resolve("input-tail.json").toFile(), Input.class));
        System.out.printf(
                "46 cut=%s first=%d stop=%d / tail=%s first=%d stop=%d%n",
                cut.passed(),
                row(cut).firstMs(),
                row(cut).stopMs(),
                tail.passed(),
                row(tail).firstMs(),
                row(tail).stopMs());
        assertTrue(cut.passed());
        assertFalse(tail.passed());
        assertEquals(row(cut).stopMs(), row(tail).stopMs());
    }
}
