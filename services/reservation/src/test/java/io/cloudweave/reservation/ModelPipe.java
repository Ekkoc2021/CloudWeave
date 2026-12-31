package io.cloudweave.reservation;

import org.apache.seata.core.context.RootContext;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class ModelPipe implements ModelReservations, AutoCloseable {
    private Process process;
    private BufferedReader output;
    boolean loseTryReply;
    boolean loseReleaseReply;

    void start() throws IOException {
        // Java argument file avoids the Windows command length limit. Credentials stay in the environment.
        Path args = Files.createTempFile(Path.of("target"), "model", ".args");
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, "-cp \"" + cp.replace('\\', '/') + "\" " + ModelProcess.class.getName());
        ProcessBuilder command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args.toAbsolutePath()).redirectErrorStream(true);
        command.environment().remove("CW_RESERVATION_TEST_R_PASSWORD");
        process = command.start();
        output = process.inputReader();
        if (!reply().equals("started")) throw new AssertionError("Model did not start");
        Files.deleteIfExists(args);
    }

    private String reply() throws IOException {
        String line;
        while ((line = output.readLine()) != null) {
            if (line.startsWith("CW=")) return line.substring(3);
            System.out.println("MODEL " + line);
        }
        throw new IOException("Unexpected model exit");
    }

    private boolean call(String line) {
        try {
            process.outputWriter().write(line + "\n");
            process.outputWriter().flush();
            return Boolean.parseBoolean(reply());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public boolean prepare(String project, UUID run, long tokens) {
        boolean result = call("prepare " + project + " " + run + " " + RootContext.getXID() + " " + tokens);
        if (loseTryReply) throw new IllegalStateException("Simulated lost Try reply");
        return result;
    }

    @Override
    public boolean ready(String project, UUID run, String xid) {
        return call("ready " + project + " " + run + " " + xid);
    }

    @Override
    public boolean release(String project, UUID run, String xid) {
        boolean result = call("release " + project + " " + run + " " + xid);
        if (loseReleaseReply) throw new IllegalStateException("Simulated lost release reply");
        return result;
    }

    @Override
    public void close() throws Exception {
        if (process == null || !process.isAlive()) return;
        try {
            process.outputWriter().write("stop\n");
            process.outputWriter().flush();
            process.waitFor(10, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }
}
