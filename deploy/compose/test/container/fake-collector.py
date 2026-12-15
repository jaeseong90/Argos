# SPDX-License-Identifier: Apache-2.0
#
# A stand-in of otelcol-contrib for host-agent-sync-cases.sh (Python 2.7 and 3), started by the
# test's supervisor (systemd's Restart=always) as
#   fake-collector.py --config=<file>
# Like the collector it listens where the configuration says, all on 127.0.0.1: the telemetry port
# (TCP; GET /metrics answers target_info with its instance id), the OTLP ports (TCP) and the StatsD
# port (UDP). It exits 1, as the collector does, when one of those ports is taken or the
# configuration holds the text of /tmp/fake-srv/fail-pattern (a configuration that validates but
# does not run). SIGHUP reads the configuration again: a new instance id, and the listeners follow
# it. SIGTERM ends it. Writes /tmp/fake-srv/instance (its instance id) and loads (the count).
import os
import re
import select
import signal
import socket
import sys

F = "/tmp/fake-srv"
CFG = sys.argv[1][len("--config="):]
flags = {"hup": False, "term": False}
listeners = {}  # (proto, port) -> (socket, role)
current = {"id": ""}


def read(path):
    try:
        with open(path) as f:
            return f.read()
    except (IOError, OSError):
        return ""


def write(name, text):
    with open(os.path.join(F, name), "w") as f:
        f.write(text)


def remove(name):
    try:
        os.remove(os.path.join(F, name))
    except OSError:
        pass


def wanted(text):
    # The rendered template's listener lines (the shapes lib.sh's ha_config_ports reads).
    out = []
    udp = None
    for line in text.split("\n"):
        m = re.match(r"^        endpoint: 127\.0\.0\.1:(\d+)$", line)
        if m:
            out.append(("tcp", int(m.group(1)), "otlp"))
            udp = None
            continue
        m = re.match(r"^    endpoint: '127\.0\.0\.1:(\d+)'$", line)
        if m:
            udp = int(m.group(1))
            continue
        if line == "    transport: udp" and udp:
            out.append(("udp", udp, "statsd"))
            udp = None
            continue
        m = re.match(r"^                port: (\d+)$", line)
        if m:
            out.append(("tcp", int(m.group(1)), "telemetry"))
        udp = None
    return out


def stop(code):
    remove("instance")
    for s, _ in listeners.values():
        s.close()
    sys.exit(code)


def load():
    text = read(CFG)
    pattern = read(os.path.join(F, "fail-pattern")).strip()
    if pattern and pattern in text:
        stop(1)
    want = wanted(text)
    keys = set((p, n) for p, n, _ in want)
    for k in list(listeners):
        if k not in keys:
            listeners.pop(k)[0].close()
    for p, n, role in want:
        if (p, n) in listeners:
            continue
        if p == "tcp":
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)  # as Go does
        else:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.bind(("127.0.0.1", n))
        except socket.error:
            sys.stderr.write("fake collector: 127.0.0.1:%d/%s is in use\n" % (n, p))
            s.close()
            stop(1)
        if p == "tcp":
            s.listen(16)
        listeners[(p, n)] = (s, role)
    loads = int(read(os.path.join(F, "loads")).strip() or "0") + 1
    write("loads", "%d\n" % loads)
    current["id"] = "id-%d-%d" % (os.getpid(), loads)
    write("instance", current["id"] + "\n")


def answer(conn):
    conn.settimeout(2)
    try:
        request = conn.recv(4096).decode("latin-1")
        if request.startswith("GET /metrics "):
            body = ('# TYPE target_info gauge\ntarget_info{service_instance_id="%s",'
                    'service_name="otelcol-contrib",service_version="0.166.0"} 1\n'
                    'otelcol_process_uptime 12\n' % current["id"]).encode("utf-8")
            conn.sendall(b"HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                         + str(len(body)).encode("ascii") + b"\r\n\r\n" + body)
        else:
            conn.sendall(b"HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n")
    except socket.error:
        pass
    conn.close()


def on_hup(signum, frame):
    flags["hup"] = True


def on_term(signum, frame):
    flags["term"] = True


signal.signal(signal.SIGHUP, on_hup)
signal.signal(signal.SIGTERM, on_term)
load()
while True:
    if flags["term"]:
        stop(0)
    if flags["hup"]:
        flags["hup"] = False
        load()
    index = dict((id(s), (k[0], r)) for k, (s, r) in listeners.items())
    socks = [s for s, _ in listeners.values()]
    try:
        ready = select.select(socks, [], [], 0.5)[0]
    except (select.error, OSError):
        continue
    for s in ready:
        proto, role = index[id(s)]
        if proto == "udp":
            try:
                s.recv(65535)
            except socket.error:
                pass
            continue
        try:
            conn = s.accept()[0]
        except socket.error:
            continue
        if role == "telemetry":
            answer(conn)
        else:
            conn.close()
