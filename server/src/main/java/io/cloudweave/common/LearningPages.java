package io.cloudweave.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Serve offline lessons from a private classpath directory. The Maven includes are the
 * allow-list. Only packaged script blocks may execute. This policy never applies to the
 * console, runtime responses or user-supplied knowledge documents.
 */
@RestController
@RequestMapping("/learn")
final class LearningPages {
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,63}\\.html");
    private static final Pattern BLOCK = Pattern.compile("(?is)<script(?:\\s[^>]*)?>(.*?)</script\\s*>");
    private static final String POLICY =
            "default-src 'none'; base-uri 'none'; object-src 'none'; frame-ancestors 'none'; "
                    + "connect-src 'none'; form-action 'none'; img-src data:; style-src 'unsafe-inline'; ";
    private final boolean enabled;
    private final Map<String, Lesson> cache = new ConcurrentHashMap<>();

    LearningPages(@Value("${cw.learning.enabled:true}") boolean enabled) {
        this.enabled = enabled;
    }

    @GetMapping("/status")
    ResponseEntity<Map<String, Boolean>> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("enabled", enabled));
    }

    @GetMapping("/{file:[a-z0-9-]+\\.html}")
    ResponseEntity<String> read(@PathVariable String file) {
        if (!enabled || !NAME.matcher(file).matches()) return ResponseEntity.notFound().build();
        Lesson lesson = cache.computeIfAbsent(file, LearningPages::load);
        if (lesson == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", lesson.policy())
                .body(lesson.html());
    }

    private static Lesson load(String name) {
        var page = new ClassPathResource("lessons/" + name);
        if (!page.exists()) return null;
        try {
            String html = page.getContentAsString(StandardCharsets.UTF_8);
            String reader = new ClassPathResource("lesson-links.js").getContentAsString(StandardCharsets.UTF_8);
            int end = html.lastIndexOf("</body>");
            if (end < 0) throw new IllegalStateException("Lesson must have a body: " + name);
            html = (html.substring(0, end) + "<script>" + reader + "</script>" + html.substring(end))
                    .replace("\r\n", "\n").replace('\r', '\n');
            return new Lesson(html, policy(html));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static String policy(String html) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            var sources = new LinkedHashSet<String>();
            var matcher = BLOCK.matcher(html);
            while (matcher.find()) {
                byte[] body = matcher.group(1).getBytes(StandardCharsets.UTF_8);
                sources.add("'sha256-" + Base64.getEncoder().encodeToString(hash.digest(body)) + "'");
            }
            return POLICY + "script-src " + (sources.isEmpty() ? "'none'" : String.join(" ", sources));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record Lesson(String html, String policy) {}
}
