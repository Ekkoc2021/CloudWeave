"""Dedicated, stateless toolbox for one project. No filesystem/tool paths from the client."""
from collections import Counter
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
from secrets import compare_digest

PROJECT = os.environ["CW_PROJECT"]
SECRET = (os.environ.get("CW_BOX_TOKEN") or Path("/run/secrets/box_token").read_text().strip())
if len(SECRET) < 32 or os.getuid() == 0:
    raise SystemExit("non-root uid and project secret required")


def transform(name, text):
    lines = [s.strip() for s in text.splitlines() if s.strip()]
    if name == "isolate_unique":
        return "\n".join(dict.fromkeys(lines))
    if name == "isolate_counts":
        counts = Counter(lines)
        return json.dumps(dict(lines=len(lines), distinct=len(counts),
                               duplicates=len(lines)-len(counts)), separators=(",",":"))
    raise ValueError("unsupported operation")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        self.connection.settimeout(4)
        if (self.path != "/execute" or self.headers.get("X-Project") != PROJECT or
                not compare_digest(self.headers.get("Authorization","").encode(),("Bearer "+SECRET).encode())):
            return self.send_error(403)
        try:
            size = int(self.headers.get("Content-Length", "-1"))
            if not 0 < size <= 100000 or "Transfer-Encoding" in self.headers:
                return self.send_error(413)
            data = json.loads(self.rfile.read(size))
            if set(data) != {"name","text"} or not isinstance(data["text"], str) or len(data["text"])>16000:
                raise ValueError()
            result = transform(data["name"],data["text"]).encode("utf8")
            if not result or len(result)>65536:
                raise ValueError()
        except (ValueError, TypeError, RecursionError):
            return self.send_error(400)
        self.send_response(200)
        self.send_header("Content-Type","text/plain; charset=utf-8")
        self.send_header("Content-Length",str(len(result)))
        self.end_headers()
        self.wfile.write(result)


class Box(HTTPServer):
    def get_request(self):
        connection, peer = super().get_request()
        connection.settimeout(4)
        return connection, peer


if __name__ == "__main__":
    Box(("0.0.0.0",8080), Handler).serve_forever()
