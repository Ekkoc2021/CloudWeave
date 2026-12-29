"""Loopback-only causal control for the read-only JSON POST. Uses JDK 21 and synthetic sequences."""
import argparse
from collections import Counter
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import re
import socket
import subprocess
import tempfile
import threading
import time

from http_fixture import Fixture

# Each sender uses one shared Java client across all its own calls. No external origins.
JAVA = r"""
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;

class ConnectionProbe {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        int n = Integer.parseInt(args[1]);
        boolean isolated = args[2].equals("isolated");
        String body = "{\"workOrderId\":\"WO-21\",\"account\":\"C-9\",\"filter\":{\"regions\":[\"west\",\"east\"]}}";
        try (var client = HttpClient.newHttpClient();
             var pool = Executors.newFixedThreadPool(4)) {
            for (int id = 1; id <= n; id++) {
                int seq = id;
                pool.execute(() -> {
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/joint"))
                            .timeout(Duration.ofMillis(2500))
                            .header("Content-Type","application/json")
                            .header("X-CW-Probe",Integer.toString(seq))
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                    var selected = isolated ? HttpClient.newHttpClient() : client;
                    try {
                        var r = selected.sendAsync(request,HttpResponse.BodyHandlers.ofString()).get(3,TimeUnit.SECONDS);
                        if (r.statusCode()!=200 || !r.body().contains("JOINT_OK")) {
                            System.out.println(seq+" UnexpectedReply");
                        } else System.out.println(seq+" ok");
                    } catch (Exception e) {
                        Throwable t = e;
                        while (t.getCause()!=null) t = t.getCause();
                        System.out.println(seq+" "+t.getClass().getSimpleName());
                    } finally {
                        if (isolated) selected.shutdownNow();
                    }
                });
            }
        }
    }
}
"""


def test(classes, mode, hold_ms, n, client='shared'):
    accepted = Counter()
    overlaps = []
    lock = threading.Lock()

    class Witness(Fixture):
        protocol_version = "HTTP/1.1" if mode == "keep" else "HTTP/1.0"

        def end_headers(self):
            if mode == "explicit":
                self.send_header("Connection", "close")
            super().end_headers()

        def do_POST(self):
            seq = int(self.headers["X-CW-Probe"])
            with lock:
                accepted[seq] += 1
            super().do_POST()
            if not hold_ms:
                return
            # Widen the response-finished -> close interval, also in the matched controls.
            time.sleep(hold_ms / 1000)
            self.connection.setblocking(False)
            try:
                data = self.connection.recv(4096, socket.MSG_PEEK)
            except OSError:
                return
            finally:
                self.connection.setblocking(True)
            match = re.search(rb"(?im)^X-CW-Probe: (\d+)\r", data)
            if match:
                with lock:
                    overlaps.append((seq, int(match[1])))

    class Server(ThreadingHTTPServer):
        request_queue_size = 64
        daemon_threads = False

    with Server(("127.0.0.1", 0), Witness) as server:
        worker = threading.Thread(target=server.serve_forever, args=(.02,), daemon=True)
        worker.start()
        try:
            output = subprocess.check_output(["java", "-cp", classes, "ConnectionProbe",
                                              str(server.server_port), str(n), client], text=True, timeout=150)
        finally:
            server.shutdown()
            worker.join()
    results = {int(i): reason for i, reason in (row.split() for row in output.splitlines())}
    assert set(results) == set(range(1, n+1))
    failed = {i for i,v in results.items() if v != "ok"}
    missing = results.keys() - accepted.keys()
    assert missing <= failed
    witnessed = {second for _,second in overlaps}
    return dict(mode=mode, holdMs=hold_ms, sent=n, received=sum(accepted.values()),
                unique=len(accepted), failed=len(failed), outcomes=dict(Counter(results.values())),
                seenOnPreviousSocket=len(witnessed), seenAndMissing=len(witnessed & missing),
                examples=[list(pair) for pair in overlaps if pair[1] in missing][:5])


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--client-control", action="store_true", help="Compare private and shared clients on the legacy peer")
    ap.add_argument("--output", type=Path, required=True)
    args = ap.parse_args()
    if args.output.exists() or not __debug__:
        raise SystemExit("Use a new output path and normal Python")
    rows = []
    with tempfile.TemporaryDirectory() as directory:
        source = Path(directory, "ConnectionProbe.java")
        source.write_text(JAVA, "utf8")
        subprocess.run(["javac", "-d", directory, source], check=True)
        variants = ([("legacy", mode) for mode in ("shared","isolated","isolated","shared")]
                    if args.client_control else [(arm,"shared") for arm in ("legacy","explicit","keep")])
        for hold in (0, 4):
            for mode, client in variants:
                start = time.monotonic()
                row = test(directory, mode, hold, 1200, client)
                row.update(client=client, elapsedMs=round(1000*(time.monotonic()-start)))
                rows.append(row)
                print(mode, client, hold, row["outcomes"], row["seenAndMissing"], flush=True)
    with args.output.open("x", encoding="utf8") as f:
        json.dump(dict(synthetic=True, clients=4, rows=rows), f, indent=2)
        f.write("\n")


if __name__ == "__main__":
    main()
