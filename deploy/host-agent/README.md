<!-- SPDX-License-Identifier: Apache-2.0 -->

# Argos host agent

The Argos host agent reports a Linux host's CPU, memory, swap, load, filesystems, disks, network,
TCP connections, uptime, watched processes and, optionally, a local nginx to the Argos server.
When the host stops reporting, a disk fills up or a watched process is gone, the host alert
templates (`host_down`, `host_disk_full`, `host_process_missing` and others) alert and can open an
incident.

The agent is the upstream [OpenTelemetry Collector contrib](https://github.com/open-telemetry/opentelemetry-collector-releases)
distribution, version **0.166.0** (Apache-2.0), run with an Argos configuration as the systemd
service `argos-host-agent`. Argos does not change or rebuild the collector. `install.sh` checks the
package against the SHA-256 values pinned in the script.

Supported hosts: Rocky Linux 8 and 9, other RHEL-compatible 8 and 9, and Amazon Linux 2023, on
x86_64 or aarch64 with systemd. On other Linux distributions the script warns and continues.

## What you need

- The Argos collector address that the host can reach, usually `<argos-server>:9100`.
- The CA certificate that signed the collector certificate, if it is not in the system trust
  (for example `tls/server.crt` of a Compose installation that used `--self-signed-tls`).
- A **host token**. An administrator issues one in the host agent administration
  (`POST /api/v1/admin/host-agents/tokens`). The token starts with `argos_h_` and is shown
  once. One token can serve up to 1,000 hosts. Application agent tokens (`argos_...`) are
  refused.
- The otelcol-contrib 0.166.0 package for the host: `otelcol-contrib_0.166.0_linux_amd64.rpm`
  (or `_arm64.rpm`), or the `.tar.gz` of the same release. Copy it to the host, or let the script
  download it with `--download` (needs `curl` and access to github.com).

## Install

As root, with the token in a file that only root can read:

```sh
install -m 0600 /dev/null /root/argos-host-token
vi /root/argos-host-token            # paste the argos_h_... token
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --ca-file /root/argos-ca.pem --env prod \
  --process java --process 'pg=^(postgres|postmaster)$' \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

The host appears in the host list (`GET /api/v1/hosts`) within about 30 seconds. The server
generates the same command for you (`GET /api/v1/admin/host-agents/config` returns the
configuration and the command; it never contains the token).

The script:

1. checks the options, the token's shape and the package's SHA-256, and refuses anything else;
2. installs the package (`rpm -U`, then disables the package's own `otelcol-contrib.service`), or
   unpacks the `.tar.gz` to `/opt/argos-host-agent/bin`;
3. creates the system user `argos-host-agent`;
4. writes `/etc/argos-host-agent/config.yaml` (0640, root:argos-host-agent) and checks it with
   `otelcol-contrib validate`, writes the token to `/etc/argos-host-agent/token` (0600, root) as a
   systemd `EnvironmentFile`, and copies the CA to `/etc/argos-host-agent/ca.pem`;
5. installs `/etc/systemd/system/argos-host-agent.service` (`MemoryMax=256M`, `Restart=always`,
   `NoNewPrivileges`, `ProtectSystem=full`) and starts it.

Running the script again with other options rewrites the configuration and restarts the service.
To print the configuration a host would get without changing anything (no root, no token):

```sh
sh install.sh --print-config --server argos.example.com:9100 --process java
```

## Options

| Option | Meaning |
|---|---|
| `--server <host:port>` | The Argos collector address. Required. |
| `--token-file <file>` | The file with the host token. Required for an installation. |
| `--ca-file <pem>` | The CA of the collector certificate. Default: the system trust. |
| `--server-name <name>` | The TLS name to verify when it differs from the address. |
| `--plaintext` | No TLS. Only for evaluation and demo servers that run the collector without TLS. |
| `--env <env>` | The environment of this host (`prod`, `staging`, ...). A host without application instances shows this environment. |
| `--process <name>[=<regex>]` | Watch a process. `<name>` alone matches the executable name exactly; `<regex>` is an RE2 expression over the executable name (1 to 256 characters, no `$$` or `${`). Processes with the same name are added up. At most 50. |
| `--nginx-status-url <url>` | Read a local nginx `stub_status` page: `http://127.0.0.1[:port]/path`, `http://localhost[:port]/path` or `http://[::1][:port]/path`. At most 8, one per host and port. Default: off. |
| `--ec2 auto\|on\|off` | The EC2 detector (instance id, region, zone and type from the instance metadata service, IMDSv2). Default `auto`: on when the host is an EC2 instance. |
| `--package <file>` | The otelcol-contrib 0.166.0 `.rpm` or `.tar.gz` for this machine. |
| `--download` | Download the pinned package from GitHub instead. |
| `--print-config` | Print the configuration and exit. |
| `--uninstall` | Stop and remove the service, the configuration, the token, the user and the package the script installed. |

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
`CAP_SYS_PTRACE` and `CAP_DAC_READ_SEARCH`, and only when at least one `--process` is given.
Without `--process` the service runs with no capabilities.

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
supported; nginx access and error logs are not collected.

## Liveness and retirement

The server writes `host_agent_up` for every host that has reported: 1 while the last report is less
than 60 seconds old, 0 after that. The `host_down` template alerts on it within about 3 minutes and
mutes the host's other host, nginx and EC2 alerts while it fires. A host you shut down for good
stays down until you retire it (`PUT /api/v1/admin/host-agents/{entityId}` with
`{"state": "retired"}`); a retired host that reports again becomes active.

## Operations

```sh
systemctl status argos-host-agent
journalctl -u argos-host-agent -n 100
sh install.sh --uninstall
```

To rotate the token, issue a new one, write it to the token file and run the installation again (or
replace `ARGOS_HOST_TOKEN=` in `/etc/argos-host-agent/token` and `systemctl restart
argos-host-agent`), then revoke the old token. A revoked token is refused within 5 seconds.

## Files

| File | Purpose |
|---|---|
| `install.sh` | The installer (POSIX sh). |
| `config.yaml.tmpl` | The configuration template. The server's configuration generator uses an identical copy; a server unit test checks that they are equal. |
| `test/cases.tsv`, `test/golden/*.yaml` | Option sets and the configurations they render, shared by the shell test (`deploy/compose/test/host-agent-install.test.sh`) and the server test `HostAgentConfigRendererTest`. Regenerate with `sh test/update-golden.sh` after a template change. |
