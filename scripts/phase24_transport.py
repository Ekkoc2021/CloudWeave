"""Fixed loopback model double. Optional one-shot disconnects and aggregate transport stats."""
import argparse
import threading
from http.server import ThreadingHTTPServer
from model_fixture import Handler


class MeasuredModel(Handler):
    lock = threading.Lock()
    seen = set()
    totals = dict(connections=0, requests=0, drops=0)
    inject = False
    disable_nagle_algorithm = True

    def setup(self):
        super().setup()
        self.first = True

    def do_GET(self):
        if self.path == "/transport24":
            with self.lock:
                data = dict(self.totals)
            return self.reply(data)
        super().do_GET()

    def drop_for_test(self, body):
        with self.lock:
            self.totals["connections"] += int(self.first)
            self.first = False
            self.totals["requests"] += 1
            if not self.inject:
                return False
            messages = body.get("messages") or []
            after = any(m["role"] == "tool" for m in messages)
            marker = "S24_AFTER_" if after else "S24_BEFORE_"
            for m in messages:
                content = str(m.get("content",""))
                if m["role"] == "user" and marker in content and content not in self.seen:
                    self.seen.add(content)
                    self.totals["drops"] += 1
                    return True
            return False


if __name__ == "__main__":
    cli=argparse.ArgumentParser()
    cli.add_argument("--persistent",action="store_true")
    cli.add_argument("--inject",action="store_true")
    args=cli.parse_args()
    if args.persistent:
        MeasuredModel.protocol_version="HTTP/1.1"
    MeasuredModel.inject=args.inject
    ThreadingHTTPServer(("127.0.0.1",18194),MeasuredModel).serve_forever()
