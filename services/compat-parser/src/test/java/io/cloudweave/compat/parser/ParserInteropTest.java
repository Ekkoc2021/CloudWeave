package io.cloudweave.compat.parser;

import com.google.protobuf.ByteString;
import io.cloudweave.parser.v1.Block;
import io.cloudweave.parser.v1.DocumentParser;
import io.cloudweave.parser.v1.ParseRequest;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@EnabledIfEnvironmentVariable(named = "CW_PARSER_PYTHON", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParserInteropTest {
    private static final int MAX_BYTES = 1 << 20;
    private static final String TEXT = "东区金标\r\n\n修复目标为4小时。";
    private final Path log = Path.of("target", "python-parser.log").toAbsolutePath();
    private Process server;
    private ConfigurableApplicationContext consumer;
    private DocumentParser parser;

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EnableDubbo
    static class Application {
        @DubboReference(protocol = "tri", url = "${probe.url}", scope = "remote",
                cluster = "failfast", retries = 0, timeout = 2000)
        DocumentParser client;
    }

    @BeforeAll
    void start() throws Exception {
        // Dubbo rewrites bare localhost/127.0.0.1 to a non-loopback interface.
        for (var address : InetAddress.getAllByName("localhost.")) {
            if (!address.isLoopbackAddress()) throw new IllegalStateException("Loopback required");
        }
        Files.createDirectories(log.getParent());
        var child = new ProcessBuilder(System.getenv("CW_PARSER_PYTHON"), "-I", "-B",
                "src/test/python/probe.py");
        // Don't pass the database, discovery or model credentials from the full test suite.
        var allowed = Set.of("SYSTEMROOT", "WINDIR", "PATH", "TMP", "TEMP", "TMPDIR", "LANG", "LC_ALL");
        child.environment().keySet().removeIf(key -> !allowed.contains(key.toUpperCase(Locale.ROOT)));
        server = child.redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        String ready = awaitLine("READY ", Duration.ofSeconds(20));
        int port = Integer.parseInt(ready.substring("READY ".length()));
        consumer = new SpringApplicationBuilder(Application.class)
                .web(WebApplicationType.NONE)
                .run("--spring.application.name=cw-parser-interop",
                        "--spring.main.banner-mode=off", "--logging.level.root=ERROR",
                        // These two loggers emit errors for each intentionally rejected gRPC request.
                        "--logging.level.org.apache.dubbo.rpc.cluster.filter=OFF",
                        "--logging.level.org.apache.dubbo.rpc.AsyncRpcResult=OFF",
                        "--dubbo.application.name=cw-parser-interop",
                        "--dubbo.application.qos-enable=false",
                        "--dubbo.registry.address=N/A",
                        "--probe.url=tri://localhost.:" + port);
        parser = consumer.getBean(Application.class).client;
    }

    private String awaitLine(String prefix, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (server.isAlive() && System.nanoTime() < deadline) {
            var line = Files.readAllLines(log).stream().filter(item -> item.startsWith(prefix)).findFirst();
            if (line.isPresent()) return line.get();
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new IllegalStateException("No " + prefix + " from Python process. See " + log);
    }

    @AfterAll
    void stop() throws Exception {
        try {
            if (consumer != null) consumer.close();
        } finally {
            if (server != null) {
                server.getOutputStream().close();
                if (!server.waitFor(10, TimeUnit.SECONDS)) {
                    server.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                    throw new IllegalStateException("Python process did not exit cleanly");
                }
                assertThat(server.exitValue()).isZero();
            }
        }
    }

    @Test
    void roundTripsUnicodeBlocksAndVersionWithoutFabricatedPageNumbers() {
        var input = text(TEXT).build();
        var reply = parser.parse(input);
        assertThat(reply.getJobId()).isEqualTo(input.getJobId());
        assertThat(reply.getSha256()).isEqualTo(input.getSha256());
        assertThat(reply.getEngineVersion()).isEqualTo("fixture/1");
        assertThat(reply.getPolicyVersion()).isEqualTo(input.getPolicyVersion());
        assertThat(reply.getBlocksList()).extracting(Block::getText)
                .containsExactly("东区金标", "修复目标为4小时。");
        assertThat(reply.getBlocksList()).extracting(Block::getOrdinal).containsExactly(1, 2);
        assertThat(reply.getBlocksList()).allSatisfy(block -> {
            assertThat(block.getKind()).isEqualTo(Block.Kind.PARAGRAPH);
            assertThat(block.hasPage()).isFalse();
        });
    }

    @Test
    void checksBodyLimitAtBothEdges() {
        rejected(text(""), "INVALID_SIZE");
        String limit = "x" + " ".repeat(MAX_BYTES - 1);
        assertThat(parser.parse(text(limit).build()).getBlocks(0).getText()).isEqualTo("x");
        rejected(text(limit + " "), "INVALID_SIZE");
    }

    @Test
    void checksTypeEncodingDigestAndPolicy() {
        rejected(text(TEXT).setMediaType("application/pdf"), "UNSUPPORTED_TYPE");
        rejected(text(TEXT).setSha256(ByteString.copyFrom(new byte[32])), "DIGEST_MISMATCH");
        rejected(text(TEXT).setPolicyVersion("unknown"), "INVALID_POLICY_OR_JOB");
        rejected(request(ByteString.copyFrom(new byte[] {(byte) 0xff})), "INVALID_TEXT");
    }

    @Test
    void refusesTruncatedResults() {
        rejected(text("专线").setMaxOutputBytes(5), "OUTPUT_LIMIT");
        rejected(text("x\n".repeat(101)), "BLOCK_LIMIT");
    }

    @Test
    void timeoutReachesPythonThenTheSameClientCanRecover() throws Exception {
        var slow = text(TEXT).setJobId("slow-fixture").build();
        var error = assertThrows(RpcException.class, () -> parser.parse(slow));
        assertThat(error.isTimeout()).isTrue();
        awaitLine("CALL_TERMINATED", Duration.ofSeconds(4));
        assertThat(parser.parse(text(TEXT).build()).getBlocksCount()).isEqualTo(2);
    }

    private void rejected(ParseRequest.Builder builder, String code) {
        var input = builder.build();
        var error = assertThrows(RpcException.class, () -> parser.parse(input));
        assertThat(error).hasMessageContaining(code);
    }

    private static ParseRequest.Builder text(String content) {
        return request(ByteString.copyFromUtf8(content));
    }

    private static ParseRequest.Builder request(ByteString body) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(body.toByteArray());
            return ParseRequest.newBuilder().setJobId("line-probe")
                    .setBody(body).setSha256(ByteString.copyFrom(digest))
                    .setMediaType("text/plain").setPolicyVersion("plain-v1").setMaxOutputBytes(64_000);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
