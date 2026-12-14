"""Tiny upstream used by scripts/e2e.sh (and for manual testing).

Echoes the request back as JSON. Special paths:
  /api/slow...        sleeps 5 seconds (to trigger gateway timeouts)
  /api/status/<code>  answers with that status code (302 adds a Location header)
"""

import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    def handle_any(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length).decode() if length else ""

        if self.path.startswith("/api/slow"):
            time.sleep(5)  # longer than the routes' timeout

        if self.path.startswith("/api/status/"):
            code = int(self.path.split("/")[3].split("?")[0])
            self.send_response(code)
            if code == 302:
                self.send_header("Location", "/api/somewhere-else")
            if code in (204, 304):  # these must not have a body
                self.end_headers()
                return
            payload = json.dumps({"status": code}).encode()
        else:
            payload = json.dumps(
                {
                    "method": self.command,
                    "path": self.path,
                    "body": body,
                    "headers": dict(self.headers),
                },
                indent=2,
            ).encode()
            self.send_response(200)

        self.send_header("Content-Type", "application/json")
        self.send_header(
            "X-Powered-By", "mock-upstream"
        )  # lets e2e.sh test header rules
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(payload)

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = do_OPTIONS = handle_any

    def log_message(self, *args):  # keep the terminal quiet
        pass


if __name__ == "__main__":
    port = int(os.environ.get("MOCK_PORT", "9000"))
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
