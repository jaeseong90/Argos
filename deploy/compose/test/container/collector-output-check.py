# SPDX-License-Identifier: Apache-2.0
#
# Checks what the real otelcol-contrib host agent sent (host-agent-collector.test.sh): the OTLP JSON
# lines a sink collector's file exporter wrote. Prints one PASS or FAIL line per check.
# Arguments: <metrics.json> <logs.json> <phase> where phase is "first" (settings version 1) or
# "reload" (version 2 after SIGHUP). Exit 0 when every check passed, 1 otherwise, 3 when the data
# is not complete yet (the caller waits and asks again; nothing is printed).
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import multiline_cases  # noqa: E402

metrics_file, logs_file, phase = sys.argv[1], sys.argv[2], sys.argv[3]
want_version = "1" if phase == "first" else "2"


def lines(path):
    out = []
    try:
        with open(path) as f:
            for line in f:
                line = line.strip()
                if line:
                    try:
                        out.append(json.loads(line))
                    except ValueError:
                        pass
    except IOError:
        pass
    return out


def value(v):
    for k in ("stringValue", "intValue", "doubleValue", "boolValue"):
        if k in v:
            return str(v[k])
    return json.dumps(v)


def attrs(items):
    return dict((a["key"], value(a.get("value", {}))) for a in items or [])


def points(metric):
    for kind in ("gauge", "sum", "histogram", "summary", "exponentialHistogram"):
        if kind in metric:
            return metric[kind].get("dataPoints", [])
    return []


resources = []
for doc in lines(metrics_file):
    for rm in doc.get("resourceMetrics", []):
        ra = attrs(rm.get("resource", {}).get("attributes"))
        ms = []
        for sm in rm.get("scopeMetrics", []):
            for m in sm.get("metrics", []):
                ms.append((m.get("name"), [attrs(p.get("attributes")) for p in points(m)]))
        resources.append((ra, ms))

current = [r for r in resources if r[0].get("argos.settings.version") == want_version]


def pipeline(name):
    return [r for r in current if r[0].get("argos.pipeline") == name]


def names(rs):
    return set(n for r in rs for n, _ in r[1])


log_bodies = []
log_files = {}  # file path -> [(argos.source, body)] in the order received
for doc in lines(logs_file):
    for rl in doc.get("resourceLogs", []):
        for sl in rl.get("scopeLogs", []):
            for rec in sl.get("logRecords", []):
                body = value(rec.get("body", {}))
                log_bodies.append(body)
                ra = attrs(rec.get("attributes"))
                log_files.setdefault(ra.get("log.file.path", ""), []).append((ra.get("argos.source"), body))

JAVA_DIR = "/home/u/java/"
NGINX_FILE = "/srv/nginx/access.log"


def multiline_arrived():
    # The last line of every case file and of the nginx log is in what the sink received.
    for name, events in multiline_cases.CASES:
        last = [line for line in events[-1] if line][-1]
        if not any(last in b for _, b in log_files.get(JAVA_DIR + name, [])):
            return False
    return any(multiline_cases.NGINX_LINES[-1].strip() == b for _, b in log_files.get(NGINX_FILE, []))

checks_rs = pipeline("check")
check_names = set(p.get("argos.check") for r in checks_rs for n, ps in r[1] for p in ps)
ready = bool(pipeline("top")) and bool(pipeline("self")) and bool(checks_rs) \
    and bool([r for r in current if "argos.pipeline" not in r[0]])
if phase == "first":
    ready = ready and "down" in check_names and "up" in check_names \
        and "argos.test.counter" in names(pipeline("custom")) \
        and "custom.otlp.gauge" in names(pipeline("custom")) \
        and any("ok line from the application" in b for b in log_bodies) \
        and multiline_arrived()
if not ready:
    sys.exit(3)

failed = [0]


def check(ok, desc):
    print(("PASS  " if ok else "FAIL  ") + "[%s] %s" % (phase, desc))
    if not ok:
        failed[0] += 1


raw = open(metrics_file).read()
check(all(r[0].get("argos.settings.mode") == "remote" for r in current),
      "every resource of version %s carries argos.settings.mode remote" % want_version)
check(all("argos.settings.version" in r[0] for r in resources), "every resource carries argos.settings.version")
check('"http.url"' not in raw, "no http.url attribute anywhere (the check URL is never sent)")
check('"error.message"' not in raw, "no error.message attribute anywhere (it holds the URL)")
check("127.0.0.1:1/nothing" not in raw, "the failing check's URL is nowhere in the data")
check(all(p.get("argos.check") for r in checks_rs for n, ps in r[1] for p in ps),
      "every HTTP check point carries argos.check")
if phase == "first":
    check(check_names == set(["up", "down"]), "the two checks by name: %s" % sorted(check_names))
    check("httpcheck.error" in names(checks_rs), "the failing check reports httpcheck.error")
else:
    check(check_names == set(["up"]), "after the reload only the remaining check: %s" % sorted(check_names))
top = pipeline("top")
check(all(r[0].get("process.executable.name") for r in top), "top: every process has an executable name")
check(not any(k in r[0] for r in top for k in ("process.pid", "process.command", "process.command_line",
                                               "process.owner", "process.parent_pid", "process.executable.path")),
      "top: no pid, command line, owner or path")
check(names(top) <= set(["process.cpu.utilization", "process.memory.usage"]),
      "top: only CPU utilisation and memory usage: %s" % sorted(names(top)))
check(all(r[0].get("argos.top.limit") == "5" for r in top), "top: the requested count travels as argos.top.limit")
self_names = names(pipeline("self"))
check(self_names and all(n.startswith("otelcol_") for n in self_names),
      "self: only the collector's otelcol_ metrics (%d names)" % len(self_names))
check("otelcol_process_uptime" in self_names, "self: otelcol_process_uptime")
check(any(n.startswith("otelcol_exporter_") for n in self_names), "self: exporter queue metrics")
host = [r for r in current if "argos.pipeline" not in r[0]]
check(any(n.startswith("system.cpu") for n in names(host)), "host metrics without argos.pipeline")
custom = pipeline("custom")
if phase == "first":
    check("argos.test.counter" in names(custom), "custom: the statsd counter arrives")
    check("custom.otlp.gauge" in names(custom), "custom: the OTLP gauge arrives")
    check('"spoofed-host"' not in raw, "custom: a sender's host.name is dropped (the detector's applies)")
    check(all(r[0].get("host.name") != "spoofed-host" for r in custom), "custom: host.name is the host's own")
    check(any("ok line from the application" in b for b in log_bodies), "logs: the application log line arrives")
    check(not any("secret line" in b for b in log_bodies), "logs: nothing from a .ssh directory, although the glob matches it")
    # T-SV-877: one entry per Java stack trace, ordinary lines one entry each, nginx line by line.
    for name, events in multiline_cases.CASES:
        got = log_files.get(JAVA_DIR + name, [])
        want = multiline_cases.entries(events)
        ok = [b for _, b in got] == want and all(src == "app" for src, _ in got)
        check(ok, "multiline %s: %d entries, one per event (%s)" % (name, len(want), "stack traces whole" if any(
            "\n" in e for e in want) else "every line its own entry"))
        if not ok:
            for _, b in got:
                print("      | got %r" % b[:200])
    got = log_files.get(NGINX_FILE, [])
    want = [line.strip() for line in multiline_cases.NGINX_LINES]
    check([b for _, b in got] == want and all(src == "nginx" for src, _ in got),
          "multiline: the nginx access log is read line by line (%d entries, none joined)" % len(want))
    if [b for _, b in got] != want:
        for _, b in got:
            print("      | got %r" % b[:200])
else:
    check(all(r[0].get("argos.env") == "v2" for r in current), "the new environment applies to every resource")
sys.exit(1 if failed[0] else 0)
