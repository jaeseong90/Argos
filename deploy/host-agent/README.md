<!-- SPDX-License-Identifier: Apache-2.0 -->

# Argos host agent

The Argos host agent reports a Linux host's CPU, memory, swap, load, filesystems, disks, network,
TCP connections, uptime, watched processes and, optionally, the top processes, HTTP checks, custom
metrics, log files, the system journal and a local nginx to the Argos server. When the host stops
reporting, a disk fills up, a watched process is gone or a check fails, the host alert templates
(`host_down`, `host_disk_full`, `host_process_missing` and others) alert and can open an incident.

Install it once with `--api-url`: from then on you change what a host collects in Argos
(Administration > Integrations > Host agents, collection profiles), not on the host. The host checks
its profile every minute and applies it within the limits of a local policy that only root on the
host can change (see "Remote settings").

The agent is the upstream [OpenTelemetry Collector contrib](https://github.com/open-telemetry/opentelemetry-collector-releases)
distribution, version **0.166.0** (Apache-2.0), run with an Argos configuration as the systemd
service `argos-host-agent`. Argos does not change or rebuild the collector. `install.sh` checks the
package against the SHA-256 values pinned in the script.

Supported hosts, on x86_64 or aarch64 with systemd:

| System | Package | Notes |
|---|---|---|
| Rocky Linux, RHEL and AlmaLinux 8 and 9 | `.rpm` (or `.tar.gz`) | |
| Amazon Linux 2023 | `.rpm` | |
| Ubuntu 22.04 and 24.04, Debian 12 | `.tar.gz` | Remote settings need `curl` (`apt-get install curl`). |
| Amazon Linux 2 | `.rpm` | systemd 219: a compatibility unit without ambient capabilities (see below). |

On other Linux distributions the script warns and continues.

## One-command installation (recommended)

Install with one command copied from Argos instead of moving a token, a package and the scripts by
hand. The long-lived host token never appears on a command line, in the shell history, in `ps` or
in the output.

1. An administrator opens Administration > Integrations > Host agents > **Add hosts**, chooses a
   name, teams, a collection profile, how many hosts may use it (default 50) and when it expires
   (default 24 hours). Argos shows a command with an **enrollment code** (`argos_e_...`) once.
2. On each host, run it with root rights:

```sh
curl -fsSL https://argos.example.com/install/host.sh | sudo sh -s -- --url https://argos.example.com --code argos_e_...
```

With a private CA, give the CA both to curl and to the script (the "private CA" variant of the
command):

```sh
curl -fsSL --cacert /root/argos-ca.pem https://argos.example.com/install/host.sh \
  | sudo sh -s -- --url https://argos.example.com --code argos_e_... --ca-file /root/argos-ca.pem
```

What `enroll.sh` (served as `/install/host.sh`) does:

1. Checks root, `curl`, `tar`, `gzip`, `systemctl`, `sha256sum` (or openssl) and the CPU (amd64 or
   arm64). If one is missing it exits 1 and the code is not used.
2. Downloads the scripts (`/downloads/argos-host-agent.tar.gz`) from Argos into a 0700 temporary
   directory.
3. Exchanges the code for a host token of this host (`POST /api/v1/enroll` with the host name, the
   OS, the CPU and the package type). The answer is never run as shell code; every field is checked
   against its format first.
4. Compares the scripts with the SHA-256 that Argos states, and the collector package (from Argos,
   else from the GitHub release) with the SHA-256 pinned in `install.sh`. A difference stops it
   with exit 1 **before anything changes**.
5. Puts the token in a 0600 temporary file and runs `install.sh --server ... --token-file ...
   --api-url ... --package ...` in remote-settings mode (with `--ca-file` for a private CA and
   `--plaintext` for a collector without TLS), then removes the temporary directory.
6. Within a minute the host appears under Infrastructure > Hosts with the code's collection profile.
   Codes and tokens in the output show as `argos_e_****` and `argos_h_****`.

- On a host where the agent is installed, the same command **upgrades** it without using the code
  (`install.sh --upgrade`: the token, the local policy and the remote settings stay). `--url` alone
  is enough.
- The local policy options `--allow-log-root`, `--allow-log-pattern`, `--deny-remote`,
  `--telemetry-port` and `--ec2` go to `install.sh` (see "The local policy"; new installations
  only). Collection options (`--log`, `--process`, ...) are refused: the collection profile decides.
- To keep the code off the command line, use `--code-file <file>` (readable by root only) or the
  environment variable `ARGOS_ENROLL_CODE`.
- If the host name is bound to another token, the installation completes but Argos refuses its
  reports; as the warning says, an administrator binds the host to the new token on the host page
  (see "Binding").
- Argos serves the package: the installation bundle (`argos-install.sh`) puts the four pinned
  packages in `deploy/compose/downloads/host-agent/`. A Compose installation without the bundle can
  put the same four files there (Argos serves a file only with its pinned SHA-256), or let hosts
  reach GitHub.
- A collector without TLS (evaluation) installs with a warning and `--plaintext`. An `http://` Argos
  address needs `--plaintext` (the code and the token cross the network unencrypted; evaluation
  only).
- Exit codes: 0 done; 1 a step failed (the message names it; before any change the code is not
  used); 2 usage error (nothing changed); otherwise the exit code of `install.sh`. If `install.sh`
  fails, the host token issued for this host stays unused (revoke it in the administration, or run
  the same command again for a new one).

The sections below install with a token and a package by hand (local mode, configuration
management tools, or when an enrollment code is not an option).

## What you need

- The Argos collector address that the host can reach, usually `<argos-server>:9100`.
- The CA certificate that signed the collector certificate, if it is not in the system trust
  (for example `tls/server.crt` of a Compose installation that used `--self-signed-tls`).
- A **host token**. An administrator issues one in the host agent administration
  (`POST /api/v1/admin/host-agents/tokens`). The token starts with `argos_h_` and is shown
  once. Application agent tokens (`argos_...`) are refused.
  - **Issue one token per team and environment.** The token is the trust boundary: a host with
    the token can report under the name of any other host of the same token, but not of hosts
    bound to another token (see "Binding" below).
  - Teams chosen when the token is issued (`teams`, up to 20) are given to every host that reports
    through it: team members see those hosts and a host-down incident goes to those teams. The
    install script has no team option; the token decides.
  - A host token expires after 365 days by default (`expires_in_days` 1 to 3650; a token that
    never expires only with `"no_expiry": true`). Its expiry is in the token expiry gauge and the
    `cert_token_expiry` alert template.
  - One token serves up to 1,000 hosts, adds up to 60 new hosts a minute and sends up to 20,000
    data points a second (server keys `argos.host-agent.*`).
- The otelcol-contrib 0.166.0 package for the host: `otelcol-contrib_0.166.0_linux_amd64.rpm`
  (or `_arm64.rpm`), or the `.tar.gz` of the same release. Copy it to the host, or let the script
  download it with `--download` (needs `curl` and access to github.com).
- For remote settings: the Argos address users open (`https://argos.example.com`), reachable from
  the host, and `curl`.
- The whole `deploy/host-agent` directory on the host (`install.sh`, `lib.sh`,
  `argos-host-agent-sync`, `config.yaml.tmpl`).

## Install

As root, with the token in a file that only root can read:

```sh
install -m 0600 /dev/null /root/argos-host-token
vi /root/argos-host-token            # paste the argos_h_... token
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --ca-file /root/argos-ca.pem --api-url https://argos.example.com \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

The host appears under Infrastructure > Hosts within a minute with the collection profile it is
assigned (the token's default profile, else `Default`). Change the profile in Argos to collect more
(processes, logs, checks); the host applies it within a minute.

Without `--api-url` the installation is in **local mode**: the collection options are given to
`install.sh` and changed only by running it again on the host:

```sh
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --ca-file /root/argos-ca.pem --env prod \
  --process java --process 'pg=^(postgres|postmaster)$' \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

The server generates either command for you (`GET /api/v1/admin/host-agents/config` returns the
configuration and the command; it never contains the token).

The script:

1. checks the options, the token's shape and the package's SHA-256, and refuses anything else;
2. installs the package (`rpm -U`, then disables the package's own `otelcol-contrib.service`), or
   unpacks the `.tar.gz` to `/opt/argos-host-agent/bin`;
3. creates the system user `argos-host-agent`;
4. writes the token to `/etc/argos-host-agent/token` (0600, root) as a systemd `EnvironmentFile`,
   copies the CA to `/etc/argos-host-agent/ca.pem`, writes the installation settings
   (`install.conf`) and the local policy (`policy`, both root:root 0644), and installs `lib.sh`,
   the template and `argos-host-agent-sync` to `/opt/argos-host-agent` (root, not writable by the
   agent);
5. writes the configuration and checks it with `otelcol-contrib validate`: in local mode
   `/etc/argos-host-agent/config.yaml` (0640, root:argos-host-agent), in remote mode
   `/var/lib/argos-host-agent/config.yaml` (0640, owned by the agent, because the sync rewrites it);
6. installs `/etc/systemd/system/argos-host-agent.service` (`MemoryMax=256M`, `Restart=always`,
   `NoNewPrivileges`, `ProtectSystem=full`) and starts it; in remote mode also
   `argos-host-agent-sync.service` and `.timer` (every minute, and right away).

Running the script again with other options rewrites the configuration and restarts the service.
To print the configuration a host would get without changing anything (no root, no token):

```sh
sh install.sh --print-config --server argos.example.com:9100 --process java
# the configuration a remote settings body gives (as the sync renders it):
sh install.sh --print-config --server argos.example.com:9100 --api-url https://argos.example.com \
  --settings-file profile.txt
```

## Options

| Option | Meaning |
|---|---|
| `--server <host:port>` | The Argos collector address. Required. |
| `--token-file <file>` | The file with the host token. Required for an installation. |
| `--ca-file <pem>` | The CA of the collector certificate. Default: the system trust. |
| `--server-name <name>` | The TLS name to verify when it differs from the address. |
| `--plaintext` | No TLS. Only for evaluation and demo servers that run the collector without TLS. Also allows an `http://` `--api-url`. |
| `--api-url <url>` | Turn on remote settings: the Argos address (`https://host[:port][/path]`, no user information or query). Collection options are then refused here; they come from the host's collection profile. |
| `--remote-settings on\|off` | `off` keeps local mode although `--api-url` is given. |
| `--allow-log-root <dir>` | Also let remote settings read logs under this directory (repeat). Default roots: `/var/log /opt /srv /data /app /apps /home`. |
| `--allow-log-pattern <glob>` | Also let remote settings read files named like this (repeat, for example `'*.json'`). Default: `*.log *.out *.err *.txt *_log *access_log* catalina.*` and files right under `/var/log` without an extension. A pattern of wildcards only is refused. |
| `--deny-remote <feature>` | Never let remote settings turn on `logs`, `journald`, `process`, `http_check` or `custom_metrics` (repeat). The capability the feature needs is left out of the unit. |
| `--telemetry-port <port>` | The port on `127.0.0.1` where the agent serves its own metrics (1024 to 65535, not 4317 or 4318). Default: 8888; give another one when 8888 is taken on the host. Written to the local policy; never a remote setting. See "Ports". |
| `--env <env>` | The environment of this host (`prod`, `staging`, ...). A host without application instances shows this environment. |
| `--process <name>[=<regex>]` | Watch a process. `<name>` alone matches the executable name exactly; `<regex>` is an RE2 expression over the executable name (1 to 256 characters, no `$$` or `${`). Processes with the same name are added up. At most 50. **Warning**: to read processes of other users the service gets `CAP_SYS_PTRACE` and `CAP_DAC_READ_SEARCH`, which let the agent read the memory of any process and any file on the host. Use it only when you need process counts; the script prints a warning line. |
| `--nginx-status-url <url>` | Read a local nginx `stub_status` page: `http://127.0.0.1[:port]/path`, `http://localhost[:port]/path` or `http://[::1][:port]/path`. At most 8, one per host and port. Default: off. |
| `--log <glob>[=<source>]` | Send the lines of these log files: an absolute path where `*`, `?` and `[...]` match within a directory and `**` matches directories. `<source>` names them in the Logs screen (lower case letters, digits, `_`, `.`, `-`, at most 32; default `file`; `java`, `nginx`, `nginx_error` and `journald` are reserved). At most 20 options and 500 matching files. Paths under `/proc`, `/sys`, `/dev`, `/run` and the agent's own directories are refused. See "Logs". |
| `--nginx-access-log <path>` | Send an nginx access log (combined format, optionally with the fields in "nginx logs"). At most 8. |
| `--nginx-error-log <path>` | Send an nginx error log. At most 8. |
| `--journald[=<unit>,...]` | Send the system journal at info and above: every unit, or only the units given (at most 50). |
| `--top-processes <n>` | Every 30 seconds, the CPU and memory of every process by executable name; the server keeps the top `<n>` by CPU and by memory (0 to 50, 0 = off). No command lines, users or pids. |
| `--http-check <name>=<url>` | Request `<url>` (`http` or `https`, no user information, quotes, spaces or `$`, at most 512 characters) every 30 seconds with a 10 second timeout and report up, status and time as the check `<name>` (lower case letters, digits, `_`, `.`, `-`, at most 32). The URL itself is not sent to Argos. At most 20. |
| `--custom-metrics-otlp` | Accept custom metrics over OTLP on `127.0.0.1:4317` (gRPC) and `127.0.0.1:4318` (HTTP). |
| `--custom-metrics-statsd <port>` | Accept custom metrics over DogStatsD on UDP `127.0.0.1:<port>` (1024 to 65535). |
| `--ec2 auto\|on\|off` | The EC2 detector (instance id, region, zone and type from the instance metadata service, IMDSv2). Default `auto`: on when the host is an EC2 instance. |
| `--package <file>` | The otelcol-contrib 0.166.0 `.rpm` or `.tar.gz` for this machine. |
| `--download` | Download the pinned package from GitHub instead. |
| `--upgrade` | With `--package` or `--download`: replace otelcol-contrib, `lib.sh`, the template and the sync script, keeping the token, the policy and the settings. See "Upgrade". |
| `--print-config` | Print the configuration and exit. With `--api-url` and `--settings-file <file>`, the configuration of that remote settings body. |
| `--uninstall` | Stop and remove the services and the timer, the configuration, the token, the policy, the state directory (log offsets, queue, remote settings), the user and the package the script installed. |

Exit codes: 0 done, 1 failure, 2 usage error.

## What is collected

Every 15 seconds: CPU by state, load, memory, swap, every real filesystem (not tmpfs, overlay,
proc and similar; mount points under `/dev`, `/proc`, `/sys`, `/run`, `/snap` and container
storage are left out), disk and network counters (not `lo`), TCP connections by state, process
counts by status and uptime. The metric names are `host_*` and `nginx_*` (docs/27 section 2.2).

Watched processes are reported by the name you gave: the number of running processes, their CPU
and their resident memory, summed. **Command lines, arguments, owners, pids and executable paths
are not collected**: the configuration turns them off in the collector and the server drops them if
they arrive. Processes that are not watched are only counted.

To read the executables of other users' processes, the service gets the capabilities
`CAP_SYS_PTRACE` and `CAP_DAC_READ_SEARCH`, and only when at least one `--process` is given (in
remote mode: unless the policy denies `process`). Without `--process` and the file log options the
service runs with no capabilities. `--top-processes` needs none: process names, CPU and memory are
readable by every user.

Every resource the agent sends carries `argos.settings.version` (the applied profile version, `0`
in local mode) and `argos.settings.mode` (`remote` or `local`), so Argos shows which settings a
host runs.

**Top processes** (`--top-processes`): the executable name (or the base name of the command when
the executable cannot be read), CPU utilisation and resident memory of every process every 30
seconds; Argos keeps the top `<n>` by CPU and by memory per scrape. The collector drops pids,
command lines, owners and paths before sending.

**HTTP checks** (`--http-check`): each check is its own receiver; every point carries the check name
(`argos.check`), and the collector deletes the URL (`http.url`) and the error text (which repeats the
URL) before sending. The template `http_check_down` alerts when a check fails for 2 minutes.

**Custom metrics** (`--custom-metrics-otlp`, `--custom-metrics-statsd`): applications on the host
send metrics to the loopback address only; nothing listens on other addresses. A sender cannot set
the host or Argos attributes: `host.*`, `os.*`, `cloud.*` and `argos.*` are removed and the agent's
own are added. Argos stores them as `custom_<name>` on the host (at most 1,000 series a host). When
a Datadog Agent still runs on the host, pick another StatsD port than 8125.

Names and tags become lower case, with `_` for any other character than `a-z`, `0-9` and `_`. A tag
whose key Argos sets on the host itself (`env`, `team`, `service`, `instance`, `host`, `version`
and the other entity tag keys) is kept as `tag_<key>`, so `#env:prod` arrives as `tag_env="prod"`;
the host's own `env` comes from `--env`. To try it from a shell (bash's `/dev/udp` works on every
distribution; netcat needs a wait of at least 1 second, nmap-ncat on RHEL and Rocky Linux refuses
`-w0`):

```sh
echo 'orders.created:1|c|#shop:web' > /dev/udp/127.0.0.1/18125
echo 'orders.queue_depth:7|g|#shop:web' | nc -u -w1 127.0.0.1 18125
```

They appear within about 30 seconds (15-second aggregation, then the next send) as
`custom_orders_created{shop="web"}` and `custom_orders_queue_depth{shop="web"}`.

**The agent itself**: the collector's own metrics (queue size and capacity, failed and refused
points, memory, uptime) are read from `127.0.0.1:8888` (or the `--telemetry-port`) every 30 seconds
and sent as `host_agent_*`; the templates `host_agent_log_queue_filling` and
`host_agent_send_failing` warn.

### Ports

The collector listens on the loopback address only: its own metrics on TCP 8888 (or
`--telemetry-port`), and with custom metrics TCP 4317 and 4318 (`--custom-metrics-otlp`) and the
UDP port of `--custom-metrics-statsd`. When another process already listens on one of them on
`127.0.0.1` or on all addresses, the collector would stop at start-up and systemd would restart it
every 5 seconds. So `install.sh` checks these ports before it changes anything (with `ss`, or
`/proc/net/tcp` and `/proc/net/udp` when the host has no `ss`) and stops with the port and what to
do:

```text
ERROR: port 8888/tcp on 127.0.0.1 is in use by another process; the agent serves its own metrics there: choose a free port with install.sh --telemetry-port <1024 to 65535>
```

The collector of an earlier installation holding its own ports is no conflict. Remote settings are
checked the same way before they are applied: a profile whose StatsD or OTLP port another process
holds is rejected with that reason, the running configuration stays, and the sync checks again
every minute, so the profile applies once the port is free.

## Logs

`--log`, `--nginx-access-log`, `--nginx-error-log` and `--journald` send log lines to Argos. They
appear in the Logs screen next to the Java agents' lines, with the host, the source and the file,
and only users who can see the host (its teams, or every host) see them.

```sh
sudo sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --package otelcol-contrib_0.166.0_linux_amd64.rpm \
  --log '/opt/shop/logs/*.log=shop' --log '/var/log/app/**/*.log' \
  --nginx-access-log /var/log/nginx/access.log --nginx-error-log /var/log/nginx/error.log \
  --journald=nginx.service,sshd.service
```

- Only lines written after the installation are sent. Rotated files are followed until they are
  read to the end; compressed files (`.gz`, `.bz2`, `.xz`, `.zst`, `.zip`) are skipped.
- In a `--log` file, a line belongs to the entry before it when it starts with white space, with
  `Caused by:` or `Wrapped by:`, or is an exception header such as
  `java.lang.IllegalStateException: order 7 failed` or `java.lang.StackOverflowError`. So a Java
  stack trace (logback, log4j2, Spring Boot, `Exception in thread "main" ...`, `Suppressed:` and
  `... 5 more` lines) is one entry: its first line is the message, the rest the stack. Empty lines
  are dropped. An entry is sent when its next entry starts, or 5 seconds after its first line (a
  trace at the end of a file waits those 5 seconds; one written more slowly than that can be split).
  nginx logs and the journal are read line by line. One entry is at most 64 KiB (16 KiB for nginx).
- The level is ERROR, WARN or INFO: from a `level=` or `"level":` field, else from a word such as
  `ERROR`, `SEVERE`, `FATAL` or `WARN` in the line, else INFO (ERROR when a stack trace follows).
- The journal sends only `MESSAGE`, `PRIORITY`, `SYSLOG_IDENTIFIER` and `_SYSTEMD_UNIT`; command
  lines, executable paths, process and user ids never leave the host. The service joins the
  `systemd-journal` group to read it.
- **Masking**: the server masks every line like the Java agents' lines (secret `key=value` values,
  `Bearer` tokens, Argos tokens, e-mail addresses, card numbers, Korean phone and resident
  numbers, JWTs) and applies the server's default IP mode (privacy settings) to IPv4 addresses.
- **Warning**: to read log files of other users the service gets `CAP_DAC_READ_SEARCH`, which lets
  the agent read any file on the host. It reads only the paths you give (never its own token or
  state directory, `/etc/shadow` or `/etc/gshadow`); the script prints a warning line.
- **When the Argos server is down**: file offsets and a send queue of at most 1 GiB are kept in
  `/var/lib/argos-host-agent` (mode 0700), so the lines written meanwhile are sent when the server
  is back. When the queue is full the agent stops reading (it does not drop lines); lines are lost
  only if logrotate deletes a file the agent has not read yet. Keep enough rotated files for the
  longest server outage you expect, and keep 1 GiB free on the host.
- Limits on the server (per token and per host, lines and bytes a second; see
  `argos.host-agent.log-*`) make the agent wait and send again; nothing is dropped unless one
  request is larger than the limit itself.

### nginx logs

The access log is read in the `combined` format. Add these fields to the end of your `log_format`
to get the upstream address, status and times:

```nginx
log_format argos '$remote_addr - $remote_user [$time_local] "$request" '
                 '$status $body_bytes_sent "$http_referer" "$http_user_agent" '
                 '"$http_x_forwarded_for" rt=$request_time ua="$upstream_addr" '
                 'us="$upstream_status" urt="$upstream_response_time" '
                 'uct="$upstream_connect_time" uht="$upstream_header_time" rl=$request_length';
access_log /var/log/nginx/access.log argos;
```

Each access line becomes a log entry (5xx ERROR, 4xx WARN, others INFO) with the method, the path
without the query, the status, the client address (by the IP mode), the user agent and the times.
The remote user and every query value are not stored. Argos also counts the lines per host:
`nginx_http_requests` by `status_class`, `nginx_request_time` (`stat` avg, p95, max, in ms) and
`nginx_http_5xx_percent` (only for ten seconds with at least 10 responses, so one failed request
on a quiet host does not read 100 %), and the template `nginx_5xx_rate` warns when 5 % or more of the
responses of a host are 5xx for 5 minutes (a warning only, it does not open an incident).

Error log lines keep their severity (`error` and above ERROR, `warn` WARN) and the cause of an
upstream failure (`connection_refused`, `timed_out`, `no_live_upstreams`, ...).

## nginx

Enable the stub_status page on a loopback address of the host, for example:

```nginx
server {
    listen 127.0.0.1:8080;
    location = /nginx_status { stub_status; allow 127.0.0.1; deny all; }
}
```

and add `--nginx-status-url http://127.0.0.1:8080/nginx_status`. Argos shows active, reading,
writing and waiting connections, requests, accepted and handled connections, and computes dropped
connections and `nginx_up`. The templates `nginx_down` (critical, can open an incident) and
`nginx_dropped_connections` (warning) use them. Remote nginx servers and HTTPS status pages are not
supported. For the access and error logs see "nginx logs".

## Remote settings

With `--api-url` the timer `argos-host-agent-sync.timer` runs `argos-host-agent-sync` every minute
(and 30 seconds after boot, and right after the installation) as the agent user, never as root:

1. `GET <api-url>/api/v1/host-agent/settings?host=<host name>` with the host token and the ETag of
   the last answer. Nothing changed: `304`, nothing to do.
2. A new profile version: the option lines are read by the same code as `install.sh` (`lib.sh`,
   nothing is executed), checked against the local policy, rendered from the installed template,
   checked for ports another process holds (see "Ports"), checked with `otelcol-contrib validate`
   and swapped in atomically.
3. The collector reloads on `SIGHUP`. Unless it serves its own metrics again within 30 seconds and
   stays up, the previous configuration is put back.
4. `POST <api-url>/api/v1/host-agent/settings/status`: `applied`, or `rejected` with the reason
   (shown in Argos next to the host), and `unchanged` once an hour.

When the server answers `429` the sync waits for `Retry-After`; on errors it waits 60 seconds,
doubling up to an hour. The token is passed to `curl` on its standard input and never printed. A
CA given with `--ca-file` is tried first for the API address, then the system trust. To use a
proxy, add `Environment=https_proxy=http://proxy:3128` with `systemctl edit
argos-host-agent-sync.service`.

### The local policy

`/etc/argos-host-agent/policy` (root:root 0644) limits what remote settings can do on the host:

```text
remote_settings on
logs on
journald on
process on
http_check on
custom_metrics on
telemetry_port 8888
log_root /var/log
...
log_pattern *.log
...
```

- A remote log path must be under a `log_root` and its file name must match a `log_pattern` (or be
  a file right under `/var/log` without an extension, such as `messages` or `secure`). Remote
  paths may use the wildcards `*`, `?` and `**`, not `[...]`.
- Never allowed, whatever the policy says: `/etc/shadow*`, `/etc/gshadow*`, `/root`, any `.ssh`
  directory, `*.pem`, `*.key`, `*.p12`, `*.jks`, `*.keystore`, `/var/log/btmp`, `wtmp`,
  `lastlog`, `faillog`, `/proc`, `/sys`, `/dev`, `/run` and the agent's own directories. The
  collector configuration also excludes these paths, so a wildcard that reaches them reads nothing.
- Remote settings can never change the server address, the token, the CA, TLS, the exporters or the
  policy itself; those options in a profile reject the whole profile.
- `install.sh --allow-log-root`, `--allow-log-pattern`, `--deny-remote` and `--telemetry-port`
  write the policy; root may also edit it. The next check (within a minute) renders the profile again under the new
  policy; when the running profile is no longer allowed the agent falls back to the installation's
  defaults (version 0) and reports the reason.
- At installation the unit gets the capabilities the policy may need: `CAP_DAC_READ_SEARCH` for
  logs, `CAP_SYS_PTRACE` and `CAP_DAC_READ_SEARCH` for processes, the `systemd-journal` group for the
  journal. `--deny-remote` leaves them out; the script prints one warning line for what it grants.
- The collector follows symbolic links: a link inside an allowed directory that points elsewhere is
  read as well, so whoever can write to an allowed log directory must be trusted.

To force a check now: `systemctl start argos-host-agent-sync.service`;
`journalctl -u argos-host-agent-sync` shows every check.

## Upgrade

The Argos server never upgrades hosts. Argos marks hosts whose collector is older than the version
it pins. To upgrade, copy the new `deploy/host-agent` directory and package to the host and run:

```sh
sh install.sh --upgrade --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

With the one-command installation, the same command (`curl -fsSL https://<argos>/install/host.sh |
sudo sh -s -- --url https://<argos>`, no code needed) runs this upgrade with the scripts and the
package of the Argos server's version.

The token, the policy (with the telemetry port) and the installation settings stay. In local mode the stored options
(`/etc/argos-host-agent/options`) are rendered again; in remote mode the running configuration
stays and the next check renders the profile with the new template.

## Amazon Linux 2

Amazon Linux 2 has systemd 219, which has no ambient capabilities and no `StateDirectory`. The
script installs a compatibility unit (`MemoryLimit=256M`, no capabilities) and creates
`/var/lib/argos-host-agent` itself. The agent then cannot read log files of other users or the
executables of their processes (process names, CPU and memory still work); the script warns and
the settings status shows `caps=none`. Make such logs readable by the `argos-host-agent` user (for
example a group with read access) to collect them.

## Liveness and retirement

The server writes `host_agent_up` for every host that has reported: 1 while the last report is less
than 60 seconds old, 0 after that. The `host_down` template alerts on it within about 3 minutes and
mutes the host's other host, nginx and EC2 alerts while it fires. A host you shut down for good
stays down until you retire it (`PUT /api/v1/admin/host-agents/{entityId}` with
`{"state": "retired"}`); a retired host that reports again through its token becomes active.

Binding: a host (its host name) is bound to the host token of its first accepted report. Reports
of the same host name through another token are refused (`partial success` in the collector log,
reason `host_bound_to_other_token`) and leave a `HOST_AGENT_BINDING_REFUSED` audit record. To move
a host to another token, an administrator sends `POST
/api/v1/admin/host-agents/{entityId}/rebind` with `{"token_id": "<new token id>"}` (bound at
once) or an empty body (unbound; the next accepted report binds it).

EC2: when the host agent reports first, the AWS account integration attaches the instance to the
host with the alias `ec2:<instance-id>`. When the AWS account integration registered the instance
first (under its private DNS name) and the host name differs, the two are not merged: the host
keeps its own entity with the tag `ec2_instance_id` and the server logs one WARN. An administrator
can merge them with an alias.

## Operations

```sh
systemctl status argos-host-agent
journalctl -u argos-host-agent -n 100
systemctl status argos-host-agent-sync.timer          # remote settings
journalctl -u argos-host-agent-sync -n 50
sh install.sh --uninstall
```

To rotate the token: (1) issue a new one (same teams); (2) bind each host to it with `POST
/api/v1/admin/host-agents/{entityId}/rebind` and `{"token_id": "<new token id>"}`; (3) write the
new token to the token file and run the installation again (or replace `ARGOS_HOST_TOKEN=` in
`/etc/argos-host-agent/token` and `systemctl restart argos-host-agent`). Reports between (2) and
(3) are refused and the collector does not send them again, so a few tens of seconds of points
are missing. (4) Revoke the old token; it is refused within 5 seconds. A host that keeps reporting
with a revoked token does not block the Java agents of the same address; it leaves one audit
record per token and hour.

## Files

| File | Purpose |
|---|---|
| `install.sh` | The installer (POSIX sh). |
| `lib.sh` | The options, their checks, the local policy and the renderer, shared by `install.sh` and the sync (installed to `/opt/argos-host-agent/lib.sh`). |
| `argos-host-agent-sync` | Remote settings: fetch, check, render, validate, swap, reload, report (POSIX sh and curl). |
| `enroll.sh` | The one-command installation (POSIX sh), served by the Argos server as `/install/host.sh`: exchanges an enrollment code for a host token and runs `install.sh` from the scripts tarball of the server. Not part of that tarball. Tests: `deploy/compose/test/host-agent-enroll.test.sh`. |
| `config.yaml.tmpl` | The configuration template. The server's configuration generator uses an identical copy; a server unit test checks that they are equal. |
| `test/cases.tsv`, `test/remote-cases.tsv`, `test/settings/`, `test/golden/*.yaml` | Option sets, remote settings bodies and the configurations they render, shared by the shell tests (`deploy/compose/test/host-agent-install.test.sh`, `host-agent-collector.test.sh`, which validates every golden file with the real otelcol-contrib) and the server test `HostAgentConfigRendererTest`. Regenerate with `sh test/update-golden.sh` after a template change. |

On the host:

| Path | Owner, mode | Purpose |
|---|---|---|
| `/etc/argos-host-agent/token` | root 0600 | `ARGOS_HOST_TOKEN=...`, read by systemd only. |
| `/etc/argos-host-agent/install.conf` | root 0644 | Mode, server and API address, CA, binary, unit kind. |
| `/etc/argos-host-agent/policy` | root 0644 | The local policy. |
| `/etc/argos-host-agent/options` | root 0644 | Local mode: the collection options, for `--upgrade`. |
| `/etc/argos-host-agent/config.yaml` | root:argos-host-agent 0640 | Local mode configuration. |
| `/var/lib/argos-host-agent/config.yaml` | argos-host-agent 0640 | Remote mode configuration (written by the sync). |
| `/var/lib/argos-host-agent/sync/` | argos-host-agent 0700 | ETag, applied version, previous configuration, backoff. |
| `/opt/argos-host-agent/` | root 0755 | `lib.sh`, the template, `bin/argos-host-agent-sync` (and `bin/otelcol-contrib` from a `.tar.gz`). |
