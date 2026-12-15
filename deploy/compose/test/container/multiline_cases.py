# SPDX-License-Identifier: Apache-2.0
#
# Multi-line log cases for the real otelcol-contrib host agent (host-agent-collector.test.sh,
# T-SV-877): Java stack traces in the logback and log4j2 default layouts, Spring Boot's blank line
# before the trace, "Caused by:", an indented "Suppressed:", "... N more", logback's "Wrapped by:",
# an uncaught "Exception in thread" trace, a bare java.lang.Exception and a StackOverflowError
# header, ordinary lines that must stay one entry each, a trace that is the last thing in its file
# (sent when the flush period ends) and an nginx access log that is read line by line.
#
#   python3 multiline_cases.py create <app dir> <nginx dir>  creates the files empty (before the agent
#                                                            starts: it reads from the end)
#   python3 multiline_cases.py write <app dir> <nginx dir>   appends every case to its file
#
# collector-output-check.py imports CASES and NGINX_LINES and compares what the sink received with
# entries(): one entry per event, the event's lines joined with a line feed (empty lines are not
# sent by the collector).
import os
import sys

T = "\t"

# file name -> events; an event is the lines of one log entry.
CASES = [
    ("logback.log", [
        ["2026-12-15 10:00:00.001 INFO  [main] c.e.shop.Shop - started"],
        ["2026-12-15 10:00:01.002 ERROR [http-nio-8080-exec-1] c.e.shop.Orders - Order 7 failed",
         "java.lang.IllegalStateException: order 7 is broken",
         T + "at com.example.shop.Orders.place(Orders.java:42)",
         T + "at com.example.shop.Api.post(Api.java:10)",
         T + "Suppressed: java.io.IOException: close failed",
         T + T + "at com.example.shop.Res.close(Res.java:5)",
         T + T + "... 2 more",
         "Caused by: java.sql.SQLException: connection reset",
         T + "at org.h2.Driver.connect(Driver.java:1)",
         T + "... 5 common frames omitted"],
        ["2026-12-15 10:00:02.003 ERROR [main] c.e.shop.Shop - root cause first (%rEx)",
         "java.io.IOException: disk gone",
         T + "at com.example.shop.Store.write(Store.java:3)",
         "Wrapped by: com.example.shop.StoreException: cannot save",
         T + "at com.example.shop.Store.save(Store.java:9)"],
        ["2026-12-15 10:00:03.004 INFO  [main] c.e.shop.Shop - after the errors"],
    ]),
    ("log4j2.log", [
        ["10:00:00.001 [main] INFO  com.example.shop.Shop - started"],
        ["10:00:01.002 [main] ERROR com.example.shop.Orders - failed",
         "java.lang.RuntimeException: boom",
         T + "at com.example.shop.Orders.place(Orders.java:42) ~[shop.jar:?]",
         T + "at java.base/java.lang.Thread.run(Thread.java:1583) [?:?]",
         "Caused by: java.lang.IllegalArgumentException: bad order",
         T + "at com.example.shop.Orders.check(Orders.java:7) ~[shop.jar:?]",
         T + "... 1 more"],
        ["10:00:02.003 [main] WARN  com.example.shop.Shop - a bare exception",
         "java.lang.Exception: plain",
         T + "at com.example.shop.Shop.run(Shop.java:1) ~[shop.jar:?]"],
        ["10:00:03.004 [main] ERROR com.example.shop.Shop - too deep",
         "java.lang.StackOverflowError",
         T + "at com.example.shop.Tree.walk(Tree.java:12) ~[shop.jar:?]"],
        ["10:00:04.005 [main] INFO  com.example.shop.Shop - after the errors"],
    ]),
    ("springboot.log", [
        ["2026-12-15T10:00:00.001+09:00 ERROR 1234 --- [shop] [main] o.s.boot.SpringApplication"
         "               : Application run failed",
         "",
         "org.springframework.beans.factory.BeanCreationException: Error creating bean 'orders'",
         T + "at org.springframework.beans.factory.support.Factory.create(Factory.java:1)",
         "Caused by: com.example.shop.Config$MissingError: no datasource",
         T + "at com.example.shop.Config.load(Config.java:2)",
         ""],
        ["2026-12-15T10:00:01.001+09:00  INFO 1234 --- [shop] [main] o.s.boot.SpringApplication"
         "               : next"],
    ]),
    ("uncaught.log", [
        ["2026-12-15 10:00:00 INFO worker started"],
        ['Exception in thread "worker-1" java.lang.NullPointerException: order is null',
         T + "at com.example.shop.Worker.run(Worker.java:3)",
         T + "at java.base/java.lang.Thread.run(Thread.java:1583)"],
        ["2026-12-15 10:00:01 INFO worker restarted"],
    ]),
    ("plain.log", [
        ["ERROR: plain error line"],
        ["com.example.shop.Shop - a layout that starts with the logger"],
        ["app.db: query took 5 ms"],
        ["Done"],
        ['{"level":"error","msg":"json line"}'],
        ['10.0.0.1 - - [15/Dec/2026:10:00:00 +0000] "GET / HTTP/1.1" 200 1'],
        ["Caused trouble here, not a cause line"],
        ["WARNING: An illegal reflective access operation has occurred"],
        ["com.example.shop.Widget: a colon but no exception name"],
        ["java.lang.Exception thrown somewhere in prose"],
        ["the last plain line"],
    ]),
    # Written last: the trace is the end of the file, so only the flush period sends it.
    ("tail.log", [
        ["2026-12-15 10:00:00 INFO before the end"],
        ["2026-12-15 10:00:01 ERROR the last thing in the file",
         "java.lang.IllegalStateException: written last",
         T + "at com.example.shop.End.end(End.java:1)",
         "Caused by: java.lang.RuntimeException: underneath",
         T + "... 1 more"],
    ]),
]

# nginx access lines, one entry each even when a line looks like a continuation.
NGINX_LINES = [
    '10.0.0.1 - - [15/Dec/2026:10:00:00 +0000] "GET / HTTP/1.1" 200 12 "-" "curl/8"',
    ' 10.0.0.2 - - [15/Dec/2026:10:00:01 +0000] "GET /a HTTP/1.1" 200 12 "-" "curl/8"',
    'java.lang.IllegalStateException: not a trace in an access log',
    '10.0.0.3 - - [15/Dec/2026:10:00:02 +0000] "GET /b HTTP/1.1" 502 0 "-" "curl/8"',
]


def entries(events):
    return ["\n".join(line for line in event if line != "") for event in events]


def create(app_dir, nginx_dir):
    for name in [n for n, _ in CASES]:
        open(os.path.join(app_dir, name), "w").close()
    open(os.path.join(nginx_dir, "access.log"), "w").close()


def write(app_dir, nginx_dir):
    for name, events in CASES:
        with open(os.path.join(app_dir, name), "a") as f:
            for event in events:
                for line in event:
                    f.write(line + "\n")
            f.flush()
    with open(os.path.join(nginx_dir, "access.log"), "a") as f:
        for line in NGINX_LINES:
            f.write(line + "\n")


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "create":
        create(sys.argv[2], sys.argv[3])
    elif len(sys.argv) == 4 and sys.argv[1] == "write":
        write(sys.argv[2], sys.argv[3])
    else:
        sys.exit("usage: multiline_cases.py create|write <app dir> <nginx dir>")
