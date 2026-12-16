# SPDX-License-Identifier: Apache-2.0
#
# A tiny stand-in of the Argos server for the one-command installation tests (enroll-cases.sh and
# java-enroll-cases.sh, ADR-0011 C-346, docs/27 section 3.3.14): the files of /install/*,
# /downloads/* and the enrollment exchange POST /api/v1/enroll. Python 2.7 and 3 (Amazon Linux 2
# has only Python 2). The test double of curl (fake-argos-curl.sh) answers from the same control
# directory without a network, by the same rules. Controlled by files in the directory given as the
# first argument:
#   files/<path>         GET or HEAD <path> answers 200 with this file and the ETag
#                        "sha256-<hex of the file>" (as the server's downloads); 404 with a JSON
#                        error when it does not exist
#   etag/<file name>     the ETag of that file instead; noetag: no ETag at all
#   busy/<file name>     "<n>": the next n GETs of that file answer 429 with Retry-After: 1
#   enroll.status        the status of POST /api/v1/enroll (default 200)
#   enroll.json          its body
# and writing:
#   requests.log         one line per request: "<method> <path> ua=<User-Agent>"
#   enroll-requests.log  the body of each POST /api/v1/enroll, one line each
# Arguments: <directory> <port> [<certificate> <key>] (TLS when given).
import hashlib
import os
import sys

try:
    from http.server import BaseHTTPRequestHandler, HTTPServer
except ImportError:  # Python 2
    from BaseHTTPServer import BaseHTTPRequestHandler, HTTPServer

DIR = sys.argv[1]


def path_of(*parts):
    return os.path.join(DIR, *parts)


def read(name, default=""):
    try:
        with open(path_of(name), "rb") as f:
            return f.read().decode("utf-8")
    except (IOError, OSError):
        return default


def append(name, text):
    with open(path_of(name), "ab") as f:
        f.write(text.encode("utf-8"))


def take_busy(name):
    """True while busy/<name> holds a count above 0 (the count goes down by one)."""
    raw = read(os.path.join("busy", name)).strip()
    if not raw.isdigit() or int(raw) <= 0:
        return False
    with open(path_of("busy", name), "w") as f:
        f.write("%d\n" % (int(raw) - 1))
    return True


class Argos(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, *args):
        pass

    def answer(self, code, body=b"", headers=None, head=False):
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body and not head:
            self.wfile.write(body)

    def error(self, code, error_code, head=False):
        body = ('{"error":{"code":"%s","message":"fake","details":{}}}' % error_code).encode("utf-8")
        self.answer(code, body, {"Content-Type": "application/json"}, head)

    def record(self):
        append("requests.log", "%s %s ua=%s\n" % (
            self.command, self.path, self.headers.get("User-Agent") or "-"))

    def serve_file(self, head):
        self.record()
        path = self.path.split("?", 1)[0]
        name = path.rsplit("/", 1)[-1]
        local = path_of("files", *[p for p in path.split("/") if p])
        if ".." in path.split("/") or not os.path.isfile(local):
            self.error(404, "not_found", head)
            return
        if take_busy(name):
            self.error(429, "rate_limited", head)
            return
        with open(local, "rb") as f:
            body = f.read()
        headers = {"Content-Type": "application/octet-stream"}
        if not os.path.exists(path_of("noetag")):
            etag = read(os.path.join("etag", name)).strip()
            if not etag:
                etag = '"sha256-%s"' % hashlib.sha256(body).hexdigest()
            headers["ETag"] = etag
        self.answer(200, body, headers, head)

    def do_GET(self):
        self.serve_file(False)

    def do_HEAD(self):
        self.serve_file(True)

    def do_POST(self):
        self.record()
        length = int(self.headers.get("Content-Length") or "0")
        body = self.rfile.read(length).decode("utf-8") if length else ""
        if self.path != "/api/v1/enroll":
            self.error(404, "not_found")
            return
        append("enroll-requests.log", body.replace("\n", " ").strip() + "\n")
        status = read("enroll.status").strip() or "200"
        self.answer(int(status), read("enroll.json").encode("utf-8"),
                    {"Content-Type": "application/json", "Cache-Control": "no-store"})


server = HTTPServer(("127.0.0.1", int(sys.argv[2])), Argos)
if len(sys.argv) > 4:
    import ssl
    if hasattr(ssl, "SSLContext"):
        context = ssl.SSLContext(ssl.PROTOCOL_SSLv23)
        context.load_cert_chain(sys.argv[3], sys.argv[4])
        server.socket = context.wrap_socket(server.socket, server_side=True)
    else:
        server.socket = ssl.wrap_socket(server.socket, certfile=sys.argv[3],
                                        keyfile=sys.argv[4], server_side=True)
with open(path_of("ready-%s" % sys.argv[2]), "w") as f:
    f.write("ok\n")
server.serve_forever()
