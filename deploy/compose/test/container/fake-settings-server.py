# SPDX-License-Identifier: Apache-2.0
#
# A tiny stand-in of the Argos server's host agent settings API (docs/27 section 3.3.11), for
# host-agent-sync-cases.sh (the collector's own metrics endpoint is fake-collector.py's). Python 2.7
# and 3 (Amazon Linux 2 has only Python 2). Controlled by files in the directory given as the first
# argument:
#   body, etag         the settings body and its ETag (with quotes)
#   mode               empty: normal; "401", "403", "404", "500": that status; "429 <seconds>":
#                      429 with Retry-After
#   token              the expected host token (Authorization: Bearer <token>)
# and writing:
#   requests.log       one line per request: method, path and query, If-None-Match, auth ok|bad,
#                      User-Agent
#   status.log         every status report, followed by a line "----"
# Arguments: <directory> <settings port> [<certificate> <key>] (TLS when given).
import os
import sys

try:
    from http.server import BaseHTTPRequestHandler, HTTPServer
except ImportError:  # Python 2
    from BaseHTTPServer import BaseHTTPRequestHandler, HTTPServer

DIR = sys.argv[1]


def read(name, default=""):
    try:
        with open(os.path.join(DIR, name), "rb") as f:
            return f.read().decode("utf-8")
    except (IOError, OSError):
        return default


def append(name, text):
    with open(os.path.join(DIR, name), "ab") as f:
        f.write(text.encode("utf-8"))


class Settings(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, *args):
        pass

    def answer(self, code, body=b"", headers=None):
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def record(self):
        auth = self.headers.get("Authorization") or ""
        ok = auth == "Bearer " + read("token").strip()
        append("requests.log", "%s %s inm=%s auth=%s ua=%s\n" % (
            self.command, self.path, self.headers.get("If-None-Match") or "-",
            "ok" if ok else "bad", self.headers.get("User-Agent") or "-"))
        return ok

    def forced(self):
        mode = read("mode").strip()
        if not mode:
            return False
        parts = mode.split()
        code = int(parts[0])
        headers = {}
        if code == 429:
            headers["Retry-After"] = parts[1] if len(parts) > 1 else "60"
        self.answer(code, b'{"error":"forced"}', headers)
        return True

    def do_GET(self):
        ok = self.record()
        if self.forced():
            return
        if not ok:
            self.answer(401)
            return
        if not self.path.startswith("/api/v1/host-agent/settings?host="):
            self.answer(404)
            return
        etag = read("etag").strip()
        if etag and self.headers.get("If-None-Match") == etag:
            self.answer(304, b"", {"ETag": etag})
            return
        self.answer(200, read("body").encode("utf-8"),
                    {"ETag": etag, "Content-Type": "text/plain; charset=utf-8"})

    def do_POST(self):
        ok = self.record()
        length = int(self.headers.get("Content-Length") or "0")
        body = self.rfile.read(length).decode("utf-8") if length else ""
        if self.forced():
            return
        if not ok:
            self.answer(401)
            return
        if self.path != "/api/v1/host-agent/settings/status":
            self.answer(404)
            return
        append("status.log", body + "----\n")
        self.answer(204)


settings = HTTPServer(("127.0.0.1", int(sys.argv[2])), Settings)
if len(sys.argv) > 4:
    import ssl
    if hasattr(ssl, "SSLContext"):
        context = ssl.SSLContext(ssl.PROTOCOL_SSLv23)
        context.load_cert_chain(sys.argv[3], sys.argv[4])
        settings.socket = context.wrap_socket(settings.socket, server_side=True)
    else:
        settings.socket = ssl.wrap_socket(settings.socket, certfile=sys.argv[3],
                                          keyfile=sys.argv[4], server_side=True)
with open(os.path.join(DIR, "ready-%s" % sys.argv[2]), "w") as f:
    f.write("ok\n")
settings.serve_forever()
