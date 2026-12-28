import java.io.PrintWriter;
import java.nio.file.*;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Locale;

/**
 * Independent wall-clock probe on the same forwarded PostgreSQL port as the lab.
 * No application tables, business inputs, credentials or statement text are logged.
 */
public final class LabHeartbeat {
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Provide a new CSV path");
        String url = "jdbc:postgresql://127.0.0.1:55480/cw23_recheck?connectTimeout=4&socketTimeout=10&readOnly=true";
        try (var db = DriverManager.getConnection(url, "cloudweave", System.getenv("CW_DB_PASSWORD"));
                var ping = db.prepareStatement("select 1");
                var writer = new PrintWriter(Files.newBufferedWriter(Path.of(args[0]), StandardOpenOption.CREATE_NEW))) {
            db.setReadOnly(true);
            writer.println("startUtc,rttMs,lateMs");
            long next = System.nanoTime();
            for (int i = 0; i < 3750; i++) {
                long delay = next - System.nanoTime();
                if (delay > 0) Thread.sleep(java.time.Duration.ofNanos(delay));
                var stamp = Instant.now();
                long start = System.nanoTime();
                try (var row = ping.executeQuery()) {
                    if (!row.next() || row.getInt(1) != 1) throw new IllegalStateException("Bad probe");
                }
                double millis = (System.nanoTime() - start) / 1e6;
                writer.printf(Locale.ROOT, "%s,%.3f,%.3f%n", stamp, millis, Math.max(0,start-next)/1e6);
                writer.flush();
                next = Math.max(next + 1_000_000_000L, System.nanoTime());
            }
        }
    }
}
