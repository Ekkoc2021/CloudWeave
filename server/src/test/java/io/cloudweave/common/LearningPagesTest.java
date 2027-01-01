package io.cloudweave.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

class LearningPagesTest {
    private final LearningPages pages = new LearningPages(true);

    @Test
    void eachBundledPageGetsAnIsolatedReaderAndScriptDigest() {
        for (String name : List.of(
                "identity-lab", "identity-workspaces", "identity-federation",
                "learn", "architecture-lab", "outcomes", "interview", "trace-lab", "guide", "telecom-preview", "telecom-identity", "operations-lab", "quality-center",
                "telecom-cases", "evaluation-start", "agent-api-delivery", "billing-tail",
                "evaluation-scenarios")) {
            var result = pages.read(name + ".html");
            assertThat(result.getStatusCode().value()).as(name).isEqualTo(200);
            assertThat(result.getBody()).contains("offline-source").doesNotContain("\r");
            assertThat(result.getHeaders().getFirst("Content-Security-Policy"))
                    .isEqualTo(LearningPages.policy(result.getBody()))
                    .contains("connect-src 'none'", "script-src 'sha256-", "frame-ancestors 'none'")
                    .doesNotContain("script-src 'unsafe-inline'", "unsafe-eval");
        }
    }

    @Test
    void onlyPackagedLessonNamesCanBeRead() {
        for (String path : List.of(
                "app.js", "/learn.html", "index.html", "verification/result.json",
                "../application.yml", "../static/index.html", "a/../learn.html", "..%2flearn.html",
                "private.html", "guide.html.bak")) {
            assertThat(pages.read(path).getStatusCode().value()).as(path).isEqualTo(404);
        }
    }

    @Test
    void deploymentsCanDisableTheReaderWithoutBreakingTheConsole() {
        var disabled = new LearningPages(false);
        assertThat(disabled.status().getBody()).containsEntry("enabled", false);
        assertThat(disabled.read("learn.html").getStatusCode().value()).isEqualTo(404);
        assertThat(pages.status().getBody()).containsEntry("enabled", true);
    }

    @Test
    void hashesBindToExactScriptContentsAndRejectUnlistedScripts() {
        String expected = LearningPages.policy("<script>console.log('example')</script>");
        assertThat(LearningPages.policy("<script>console.log('different')</script>"))
                .isNotEqualTo(expected);
        assertThat(LearningPages.policy("<h1>No scripts</h1>")).endsWith("script-src 'none'");
    }
}
