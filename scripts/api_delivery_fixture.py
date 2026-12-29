"""Two synthetic provider notes and two answer deltas for api_delivery_check.py."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac
import json
import os
import time


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != '/v1/chat/completions':
            return self.send_error(404)
        if not hmac.compare_digest(self.headers.get('Authorization', '').encode(), self.server.auth):
            return self.send_error(403)
        try:
            size = int(self.headers.get('Content-Length', '0'))
            if not 0 < size <= 65536:
                return self.send_error(413)
            cfg = json.loads(self.rfile.read(size))
            if cfg.get('stream') is not True or cfg.get('model') != 'fixture64':
                return self.send_error(400)
        except (ValueError, AttributeError):
            return self.send_error(400)
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.end_headers()
        for item in [dict(reasoning_content='token-A'), dict(reasoning_content='token-B'),
                     dict(content='查单'), dict(content='完成'), {}]:
            frame = dict(choices=[dict(index=0, delta=item, finish_reason='stop' if not item else None)])
            self.wfile.write(('data: ' + json.dumps(frame) + '\n\n').encode())
            self.wfile.flush()
            time.sleep(.19)
        self.wfile.write(b'data: [DONE]\n\n')


if __name__ == '__main__':
    key = os.environ['CW_DELIVERY_FIXTURE_KEY']
    if len(key) < 32:
        raise SystemExit('Use a private lab-only credential of at least 32 characters.')
    with ThreadingHTTPServer(('127.0.0.1', 18754), Fixture) as server:
        server.auth = ('Bearer ' + key).encode()
        server.serve_forever()
