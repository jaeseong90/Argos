# Changelog

All notable changes to Argos APM are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Versions before 1.0.0 make no compatibility promise; migrations from the previous 0.x minor are provided.

Every pull request adds a line under `## [Unreleased]` (in the matching `Added`, `Changed`,
`Deprecated`, `Removed`, `Fixed` or `Security` subsection) or carries the `no-changelog` label.

## [Unreleased]

### Added

- Screens for the CloudWatch collection depth (docs/27 section 3.1 item 8, ADR-0011 C-347). The
  AWS account form in Administration > Integrations has sections for collection (period with what
  each costs, settle time), the CloudWatch agent namespace (empty turns it off), extra metrics
  (presets, a table of entries with dimensions, statistic, per second, period and name, the series
  each entry found, the cost and that extra metrics are trimmed first under the cost cap), tag
  import with exclude globs, teams, endpoint overrides with the allowed host rule, and the
  cross-account role (copy or regenerate the external ID after a confirmation, the CloudFormation
  template and its deploy command). The browser checks every field with the server's rules, and
  a refusal from the server is shown under its field. The account health shows each item's last
  success, the CloudWatch agent and extra metric reasons and the series found. An EC2 host
  without the host agent shows its CloudWatch charts (CPU, network, packets, EBS, CPU credits for
  t-family, and memory, swap, disk and inodes from the CloudWatch agent) with the source and
  period; a host agent host can open them below its own charts. The new Infrastructure screen
  "AWS resources" (`/aws/resources`) lists the resources the extra metrics read, with their
  namespace, dimension, account, region, tags and open alerts, and shows each one's charts,
  latest values, tags and alerts; it appears in the menu once the user sees one.
- CloudWatch collection of AWS account connections at the depth of a full AWS integration
  (docs/27 section 3.1 item 8, ADR-0011 C-347). Every completed CloudWatch point is written once,
  after a settle time (`settle_minutes`, 3 by default) and with the gap filled after a restart or
  failed polls (up to 3 hours); the RDS CloudWatch collection uses the same window. `period`
  `auto` reads one-minute points from instances with detailed monitoring. EC2 instances gain
  packets per second, EBS balances and, for t-family, credit usage and surplus balance. The
  CloudWatch agent's memory, swap, disk and inode use (`cwagent_namespace`, `CWAgent` by default)
  is read onto the same host, disks by path, with the alert templates `ec2_disk_full` and
  `ec2_memory_high`. Up to 50 extra metric entries of any namespace (presets for ALB, NLB, NAT
  gateways, EBS, SQS and Lambda, `GET /api/v1/admin/aws-accounts/presets`) are stored as
  `aws_cw_<namespace>_<metric>` on new `aws_resource` entities seen by the connection's `teams`
  (`GET /api/v1/aws/resources`, `/{entityId}`). EC2 tags are imported as host tags (`import_tags`,
  `exclude_tag_keys`). Per-service endpoint overrides reach AWS through VPC interface endpoints.
  `aws_collection_ok` reports every minute whether each item works, with the template
  `aws_collection_failing`. A connection's external ID is a generated UUID that can be
  regenerated or typed. The installation guide has a CloudFormation template for the read-only
  role and the steps for several accounts. EC2 instances in `GET /api/v1/aws/ec2/instances` show
  `period_seconds`.
- Install agents with one command and an enrollment code (docs/27 section 3.3.14, ADR-0011 C-346).
  `curl -fsSL https://<argos>/install/host.sh | sudo sh -s -- --url https://<argos> --code <code>`
  installs the host agent in remote-settings mode; `/install/java.sh ... --user <user>` installs
  the Java agent of the code's application. The bootstrap scripts (`deploy/host-agent/enroll.sh`,
  `deploy/agent/enroll.sh`) download the scripts from Argos first, exchange the code for a token
  (written to a 0600 temporary file, never on a command line or in the output), check every field
  of the answer against its format (nothing from the server is run as shell code), compare the
  scripts with the SHA-256 Argos states and the collector package with the SHA-256 pinned in
  `install.sh` before anything changes, and then run `install.sh`. Codes and tokens show as
  `argos_e_****`, `argos_h_****` and `argos_****`. The same command on an installed host upgrades
  it without using the code. A private CA (`--ca-file`) checks both the Argos address and the
  collector. The Java script prints the `-javaagent` option and where it goes and does not change
  how the application starts. Against an evaluation or demo server whose collector runs without TLS
  both scripts warn and install with TLS off; the Java agent's `install.sh` has a new `--plaintext`
  option for this (`server.tls: false`, not with `--ca-file`).
- The installation bundle carries the four pinned OpenTelemetry Collector contrib packages of the
  host agent: `offline-bundle.sh bundle` and `save` put them under `host-agent/` (downloaded over
  HTTPS and checked against the SHA-256 values of `deploy/host-agent/install.sh`, or copied from
  `--host-agent-packages <dir>`; `--no-host-agent-packages` leaves them out), and
  `argos-install.sh` and `offline-bundle.sh load` place them in
  `deploy/compose/downloads/host-agent/`. `compose.yaml` mounts that directory read-only into the
  server (`ARGOS_DOWNLOADS_HOST_AGENT_DIR`), so hosts of a one-command installation get the package
  from Argos instead of GitHub; a missing directory changes nothing.
- Enrollment codes for the one-command installation (docs/27 section 3.3.14, ADR-0011 C-346).
  Administrators create a code in `POST /api/v1/admin/enrollment-codes` (kind `host` with teams
  and a default collection profile, or kind `java` with an application and environment; 1 to 1,000
  uses, default 50; 1 to 168 hours, default 24; at most 100 active codes). The answer shows the code
  once with the install command and its private CA variant; the database keeps only its SHA-256 and
  a 12-character prefix. `GET /api/v1/admin/enrollment-codes`, `GET .../{id}/uses` and
  `DELETE .../{id}` list, show the uses of and revoke codes. The bootstrap exchanges a code at
  `POST /api/v1/enroll` (no session, `Cache-Control: no-store`): a host code issues a new host token
  for each host, named `<code name>/<host>`, with the code's teams and default profile, and says
  when the host name is already bound to another token (no automatic rebinding); a Java code
  returns the agent token it issued at creation, which Argos keeps as a master key envelope only
  while the code is active (new error `token_limit` when the application already has five active
  tokens; `secret_unavailable` without a master key). Refused codes answer 401
  `enroll_code_invalid` with the reason (`unknown`, `expired`, `exhausted`, `revoked`) or 400
  `enroll_kind_mismatch`; ten refusals a minute from one address block it for ten minutes (429).
  New audit events `ENROLLMENT_CODE_CREATED`, `ENROLLMENT_CODE_REVOKED`, `ENROLLMENT_USED` and
  `ENROLLMENT_REFUSED`. Ended codes are deleted after 90 days.
- Screens for the one-command installation (docs/15 section 9.10, docs/27 section 3.3.14,
  ADR-0011 C-346). Administration > Integrations > Host agents starts with "Add hosts", now the
  recommended way: name, teams, collection profile, number of hosts (1 to 1,000, default 50),
  expiry (1 to 168 hours, default 24) and the Argos address (this page's address unless changed)
  give the one-line command, shown once with a copy button and a private CA variant; while the
  drawer is open a live counter ("N of M hosts installed with this code") and the list of the hosts
  that used it (with links to their pages and whether they report yet) update every few seconds.
  Below it, the enrollment codes of both kinds with prefix, uses, expiry, state and creator; the
  uses of a code open under the table, and revoke says that the tokens it issued stay valid and
  where to revoke them. The former install guide stays as "Manual install". The agent install
  guide of an application starts with "Install with one command": environment, the run-as user
  (required, not root), number of hosts and expiry; it says that the command issues a new agent
  token of the application that counts towards its five active tokens, explains `token_limit` with
  a link to the application's tokens, and counts the hosts that install. The code is kept only
  while its view is open: never in browser storage, the URL or the page once closed. Operators see
  the section disabled.
- The server serves the installation files without sign-in: `/install/host.sh`, `/install/java.sh`,
  `/downloads/argos-host-agent.tar.gz` (a reproducible bundle of the host agent scripts; its SHA-256
  is in the enrollment answer and in `GET /api/v1/about` as `host_agent_download`) and
  `/downloads/host-agent/<file>`, a collector package from `argos.downloads.host-agent-dir`
  (`ARGOS_DOWNLOADS_HOST_AGENT_DIR`) served only when its name and SHA-256 are the ones pinned in
  `deploy/host-agent/install.sh`.
- Install the host agent once and change what it collects in Argos (docs/27 section 3.3.13,
  ADR-0011 C-342 to C-344). `deploy/host-agent/install.sh --api-url https://<argos>` installs in
  remote mode: no collection options on the host; the timer `argos-host-agent-sync.timer` checks
  the host's collection profile every minute (and right after the installation) as the agent user,
  checks it against the local policy, renders and validates the configuration, swaps it in,
  reloads the collector with `SIGHUP`, puts the previous configuration back when the collector does
  not run with the new one, and reports `applied` or `rejected` with the reason. It waits for
  `Retry-After` on 429 and backs off from 60 seconds to an hour on errors. Settings are only read,
  never executed; the token reaches `curl` on its standard input only.
- A local policy on each host (`/etc/argos-host-agent/policy`, root only) limits what remote
  settings can turn on: log files only under allowed directories (`/var/log /opt /srv /data /app
  /apps /home` by default, `--allow-log-root`) with log-like names (`--allow-log-pattern`), never
  `/etc/shadow`, `/root`, `.ssh`, key files or login records; `--deny-remote logs|journald|process|
  http_check|custom_metrics` turns a feature off and leaves its capability out of the unit. Hosts
  whose policy no longer allows the running profile fall back to the installation defaults.
- New host agent collection options, locally and in profiles: `--top-processes <n>` (every
  process's CPU and memory by executable name every 30 seconds; no pids, command lines or owners
  leave the host), `--http-check <name>=<url>` (up, status and time every 30 seconds; the URL is not
  sent), `--custom-metrics-otlp` (OTLP on `127.0.0.1:4317` and `:4318`) and
  `--custom-metrics-statsd <port>` (DogStatsD on `127.0.0.1`; senders cannot set the host). The
  agent also sends its own queue, failure, memory and uptime metrics from `127.0.0.1:8888`.
  Every export carries the settings version and mode (`argos.settings.version`,
  `argos.settings.mode`).
- Host agent ports: `install.sh --telemetry-port <port>` (1024 to 65535, default 8888, written to
  the local policy, never a remote setting) moves the agent's own metrics off a taken 8888. Before
  it changes anything, `install.sh` checks with `ss` (or `/proc/net/tcp` and `/proc/net/udp`)
  whether another process listens on the telemetry port or the enabled custom metrics ports and
  stops with the port and what to do; remote settings that need a taken port are rejected with
  that reason before they are applied and are checked again every minute.
- `install.sh --upgrade --package <file>` (or `--download`) replaces the collector, the scripts and
  the template and keeps the token, the policy and the settings. `install.sh --print-config
  --api-url <url> --settings-file <file>` prints the configuration a profile gives.
- The host agent installs on Ubuntu 22.04 and 24.04 and Debian 12 (`.tar.gz`) and on Amazon Linux
  2 (systemd 219: a compatibility unit without capabilities, so the agent cannot read other users'
  log files there; the script warns and the settings status shows `caps=none`).
- Remote collection settings for the host agent, server side (docs/27 section 3.3.11, ADR-0011
  C-342). Administrators keep named, versioned collection profiles
  (`GET/POST /api/v1/admin/host-agents/profiles`, `GET/PUT/DELETE .../profiles/{profileId}`): one install.sh collection option a line (`--env`, `--top-processes`,
  `--process`, `--nginx-status-url`, `--log`, `--nginx-access-log`, `--nginx-error-log`,
  `--journald`, `--http-check`, `--custom-metrics-otlp`, `--custom-metrics-statsd`), checked with
  the rules of install.sh (one error per line), stored in the normal form install.sh prints, and
  versioned (the version moves only when the options change). The built-in profile "Default"
  (host metrics and the top 20 processes) can be edited but not deleted; a profile in use cannot be
  deleted. A host uses the profile assigned to it (`PUT /api/v1/admin/host-agents/profile-assignments`,
  up to 1,000 hosts at once), else its token's default profile (set when issuing the token or with
  `PUT /api/v1/admin/host-agents/tokens/{tokenId}/default-profile`), else Default. A preview
  (`POST .../profiles/preview`) shows the normalised lines, the problems, warnings for log paths
  hosts with the default local policy refuse, the settings body and the configuration a host would
  render. Installation options (server, token, CA, TLS, package, local policy), paths such as
  `/etc/shadow`, `/root`, `.ssh` and key files, and log paths with `[ ]` (remote log paths use
  only `*`, `?` and `**`; local install options keep `[ ]`) are refused in a profile, and the
  profile shows the log paths hosts with the default local policy would refuse when it is saved. Profile changes and
  assignments are audited (`HOST_AGENT_PROFILE_CHANGED`, `HOST_AGENT_PROFILE_ASSIGNED`).
- Settings endpoints for the host agent's sync script: `GET /api/v1/host-agent/settings` (plain
  text, `ETag`, 304 when unchanged) and `POST /api/v1/host-agent/settings/status`, authenticated
  by the host token only (no session, no cookie, `Cache-Control: no-store`), with the host binding
  and limits of the OTLP intake (403 for a host bound to another token; 429 with `Retry-After`
  beyond one request per host every 10 seconds or 100 per token a second). A host that refuses a
  version is recorded with its reason and audited at most once an hour per host and version
  (`HOST_AGENT_SETTINGS_REJECTED`) (SEC-145).
- The host list, the host detail and the host agent administration API return the collection profile,
  where it comes from (host, token or Default), the desired and the applied version, the sync state
  (never, pending, applied, rejected) with the host's reason, the last sync, the host's local policy
  summary and whether the host agent is older than the collector version this server pins
  (`agent_outdated`, `expected_version`). `GET /api/v1/hosts/{entityId}/log-sources` lists the log
  sources of the settings a host applied with the files that sent lines in the last 24 hours
  (receiving, silent, not seen) and the files no setting names.
- The host agent configuration generator (`GET /api/v1/admin/host-agents/config`) takes `api_url`,
  `remote_settings`, `allow_log_root`, `allow_log_pattern`, `deny_remote` and `profile_id`: with
  an Argos address the install command has only the installation options, `--api-url` and the
  local policy flags (collection options come from the profile; adding one is a 400), and the
  configuration shown is the profile's. It also takes `top_processes`, `http_check`,
  `custom_metrics_otlp` and `custom_metrics_statsd` for local installs, and `telemetry_port` in
  both modes (the `--telemetry-port` rules; the command and the configuration use the port).

- Top processes, HTTP checks, custom metrics and agent health from the host agent (docs/27 section
  3.3.12, ADR-0011 C-342, C-343). The server reads the `argos.pipeline` resource attribute of an
  OTLP export: `top` keeps, every 30 seconds, the processes with the most CPU and the most memory
  grouped by executable name (`GET /api/v1/hosts/{entityId}/processes?at=&sort=cpu|memory`, kept
  8 days, ClickHouse migration V012; process ids, command lines, paths and owners are never
  stored); `check` becomes `host_http_check_up`, `host_http_check_status` (0 when nothing answered)
  and `host_http_check_duration_ms` per check name (`GET /api/v1/hosts/{entityId}/checks`; the URL is
  not stored) with the new alert template `http_check_down` (critical, declares an incident);
  `custom` stores the metrics local applications send as `custom_<name>` on the host (gauges, sums
  as deltas, histograms as `_count`, `_sum` and `_max`; at most 10 labels of 128 characters, at most
  1,000 series per host, `argos.host-agent.max-custom-series-per-host`), usable in metric alert
  rules and dashboards; `self` turns the collector's own telemetry into `host_agent_queue_size`,
  `host_agent_queue_capacity`, `host_agent_queue_percent`, `host_agent_send_failed`,
  `host_agent_refused`, `host_agent_memory_bytes` and `host_agent_uptime_seconds`
  (`GET /api/v1/hosts/{entityId}/agent-health`) with the alert templates
  `host_agent_log_queue_filling` and `host_agent_send_failing`. The three templates are muted while
  the host is down (PostgreSQL migration V053). Unknown pipelines and points over the limits are
  refused as a partial success and counted by reason. The settings version and mode every export
  carries are recorded per host.
- Screens for the host agent's remote settings and data (docs/27 sections 3.3.11 to 3.3.13,
  ADR-0011 C-342 to C-345). Administration > Integrations > Host agents has a Collection profiles
  card: a list with the version, the hosts and tokens using each profile and who changed it last,
  and an editor that builds the option lines from fields (environment, top processes, watched
  processes, nginx status URLs, log files, nginx logs, the system journal and its units, HTTP
  checks, custom metrics over OTLP and StatsD), shows the server's problems and warnings at the
  field of their line, previews the option lines and the configuration a host renders, refuses a
  save over a change someone else made (with a reload) and lists the save-time warnings after
  saving. Profiles are assigned to many hosts at once; a token gets a default profile when issued
  or later. The reporting hosts show their settings state (applied, pending, rejected with the
  host's reason, never synced, local options) and mark an agent older than the pinned collector as
  Outdated. The install guide switches between local options and remote settings (`--api-url`,
  `--allow-log-root`, `--allow-log-pattern`, `--deny-remote`, a fixed profile), takes the agent
  metrics port (`--telemetry-port`), and shows the firewall note (hosts reach the collector port and,
  with remote settings, the Argos API port), the `--upgrade` command and the supported systems with
  Amazon Linux 2's limits. The host list has Settings and Agent columns; a host with a host agent
  shows its settings and local policy, the agent's own health (queues, send failures, memory,
  uptime), the top processes at a chosen time of the last 8 days sorted by CPU or memory, its HTTP
  checks and its log sources (configured against received, quiet configured sources marked).
- Host logs (docs/27 section 3.3.10, ADR-0011 C-340). The host agent sends log files
  (`install.sh --log '<glob>[=<source>]'`, up to 500 files), nginx access and error logs
  (`--nginx-access-log`, `--nginx-error-log`) and the system journal (`--journald[=<unit>,...]`,
  info and above, only the message, priority, identifier and unit). Only lines written after the
  installation are sent; Java stack traces are joined into one entry. Offsets and a send queue of
  up to 1 GiB live in `/var/lib/argos-host-agent`, so lines written while the Argos server is down
  are sent when it is back (when the queue is full the agent stops reading; it never drops lines).
  The server takes OTLP logs on the collector port with the host token, the host binding and new
  per-token and per-host limits (`argos.host-agent.log-lines-per-second`, `log-bytes-per-second`,
  `log-lines-per-host-per-second`, `log-bytes-per-host-per-second`; refused requests are retried by
  the agent and counted by reason), masks them like Java agent lines and stores them in the `logs`
  table with the host, the source, the file and attributes (ClickHouse migration V011). Host lines
  are visible to the users who can see the host. nginx access lines are parsed (method, path
  without the query, status, client address by the IP mode, user agent, request and upstream times,
  upstream address and status, `X-Forwarded-For`) and counted per host as `nginx_http_requests`
  (by `status_class`), `nginx_request_time` (avg, p95, max) and `nginx_http_5xx_percent` (only for ten seconds with at least 10
  responses, so a quiet host with one failed request does not read 100 %); the new
  alert template `nginx_5xx_rate` warns when 5 % of a host's responses are 5xx for 5 minutes (no
  incident; muted while the host is down, PostgreSQL migration V051). Error log lines keep their
  severity and the upstream failure cause. The settings endpoint
  `GET /api/v1/admin/host-agents/config` takes the same options (`log`, `nginx_access_log`,
  `nginx_error_log`, `journald`, `journald_unit`).
- Logs of every visible application and host (ADR-0011 C-340): `POST /api/v1/logs/search`,
  `/api/v1/logs/histogram` and `/api/v1/logs/export`, and `GET /api/v1/logs/facets` (top sources,
  hosts and files). The new filters `source`, `file` (prefix), `app_id` and `host_entity_id` (the
  last two only on the global endpoints) narrow the search; a value the caller may not see selects
  nothing. Every log row now has `source` (`java` for Java agent lines), `host_entity_id`, `host`,
  `file` and `attributes`, and the CSV export has the source, host and file columns.
- Logs screen for every application and host (ADR-0011 C-340): **Logs** opens `/logs` when no
  application is chosen, with source, host and file filters kept in the URL; each line shows where
  it comes from, and a host line's detail links to the host and lists the parsed nginx fields. A
  host page has **View logs**, and an application's logs link to the same search across everything.
- Host agent administration on screen (ADR-0011 C-339, C-340, C-341): the install guide takes log
  files, nginx access and error logs and the journal (checked with the server's rules, with notes
  on `CAP_DAC_READ_SEARCH` and the disk queue); a host token is issued with teams and an expiry, or
  the explicit **Never expires** (an empty expiry is no longer read as never); each host shows its
  token and can be rebound after a confirmation; teams have a **Hosts** tab.
- Hosts land on teams (ADR-0011 C-341 (1)): a host token takes up to 20 teams
  (`POST /api/v1/admin/host-agents/tokens` `teams`), the hosts bound to the token get them, team
  members see those hosts, and a host-down incident goes to those teams. Administrators assign
  hosts to a team directly with `GET/PUT /api/v1/admin/teams/{teamId}/entities?kind=host` (the
  default `kind=database` keeps the database list as before). The token list shows the teams and
  the number of active hosts, and the host agent list the bound token and when it was bound.
- Host agent for Linux hosts (docs/27 section 3.3, ADR-0011 C-336). `deploy/host-agent/install.sh`
  installs the upstream OpenTelemetry Collector contrib 0.166.0 (pinned SHA-256, from a local
  package or `--download`) on Rocky Linux 8 and 9 or Amazon Linux 2023 as the systemd service
  `argos-host-agent` with an Argos configuration, a host token (`argos_h_...`, issued under
  `/api/v1/admin/host-agents/tokens`, application tokens are refused) and optional watched
  processes (`--process`) and local nginx status pages (`--nginx-status-url`). The server takes
  OTLP metrics on the collector port 9100 with the same TLS, writes `host_*` and `nginx_*` metrics
  on the host entity (EC2 hosts get the `ec2:<instance id>` alias and cloud tags, so the AWS
  integration and Java agents land on the same host), never stores process command lines,
  arguments, owners or pids, and computes `host_agent_up` and `nginx_up` every 15 seconds.
  `/api/v1/hosts` lists hosts with their latest CPU, memory, disk and load; eleven alert templates
  (host not reporting, CPU, memory, disk, inodes, swap, load, missing process, network errors,
  nginx down, nginx dropping connections) feed alerts and incidents, and `host_down` mutes the same
  host's other alerts. Retire a decommissioned host with `PUT /api/v1/admin/host-agents/{id}`.
- Kafka and Amazon MSK monitoring (docs/27 section 3.2, ADR-0011 C-335). Admins register a cluster
  under `/api/v1/admin/kafka-clusters` (bootstrap servers, PLAINTEXT, SSL, SASL SCRAM or PLAIN with
  a write-only password, or AWS MSK IAM over the server default credential chain with an optional
  role to assume) and test it before saving. The server polls each cluster with the Kafka Admin
  API only (no consumer, no producer, no call that changes offsets or data) and writes
  `kafka_*` metrics for clusters, brokers, topics and consumer groups: brokers up against those
  seen in the last 24 hours, controller, offline, under-replicated and under-min-ISR partitions,
  topic inflow, consumer lag in messages and estimated seconds, stalled groups, groups without
  members that still have lag, and topics on the watch list that stopped receiving messages.
  `/api/v1/kafka/clusters` lists these clusters together with MSK clusters found by the AWS
  integration, and ten alert templates (cluster unreachable, broker down, no controller, offline,
  under-replicated and under-min-ISR partitions, lag, stalled or memberless consumers, stopped
  inflow past each watched topic's own idle limit) feed alerts and incidents. A cluster appears
  from its registration on, so one that never answers still alerts as unreachable. Disable
  collection with `argos.integrations.kafka.enabled=false`.
- AWS account connections for EC2 and Amazon MSK, and incidents from alerts without an application
  (docs/27 sections 3.1 and 3.4, ADR-0011 C-334 and C-337). Admins add an AWS account under
  `/api/v1/admin/aws-accounts` (an IAM user's access key with a write-only secret, or the server's
  own role, optionally assuming a role; regions, EC2 tag filter, env, team and name tag keys) and
  test it before saving; the test names the IAM action of any denied call. The server finds the
  EC2 instances and provisioned MSK clusters with read-only calls, registers hosts (alias
  `ec2:<instance id>`, team from the team tag), MSK clusters, brokers and consumer groups, writes
  EC2 status checks, scheduled events and running state every minute and CloudWatch metrics every
  5 minutes (`aws_ec2_*`, `aws_msk_*`, consumer lag per group and topic), archives instances 24
  hours after they terminate, shows a monthly CloudWatch cost estimate and refuses a save over the
  account's cap (`cost_limit`, default USD 50, discovering a new connection during the save); a
  connection that grows past its cap keeps its status checks and requests only the CloudWatch
  metrics the cap pays for, incident alert metrics first (`cost.status` `cost_limited`, meter
  `argos_aws_cost_limited`). `/api/v1/aws/ec2/instances` and
  `/api/v1/aws/msk/clusters/{id}` show the facts, and fourteen alert templates (status check
  failed, not running, scheduled event, CPU, CPU credit, MSK not active, no controller, offline,
  under-replicated and under-min-ISR partitions, disk, CPU, consumer lag, stopped inflow) feed
  alerts. A critical alert without an application (an EC2 instance, an MSK cluster, a host, a
  network device) now declares or joins an incident like application alerts do: the incident
  names the teams that received the alert and owned the affected entities, notifies them, and is
  visible only to their members and to users of every application.
- Hosts and Kafka screens (docs/27 section 4, ADR-0011 C-333 to C-337, beta). The area formerly
  named Network is now Infrastructure and adds Hosts (`/hosts`: Rocky Linux, Amazon Linux and EC2
  hosts with status, source, CPU, memory, disk and open alerts, problems first; a host page with
  facts, filesystems, watched processes, nginx, Java instances, EC2 status checks and scheduled
  events, and host agent charts) and Kafka clusters (`/kafka`: self-managed and MSK clusters, an
  unreachable cluster first with its reason; a cluster page with brokers, topics with stopped
  inflow and consumer groups; a consumer group page with lag per topic). Administration >
  Integrations (formerly DB monitoring) gets tabs for database targets, AWS accounts (status,
  what was found, the CloudWatch cost against the cap, a connection test that names the reason
  and the IAM action, a write-only secret), Kafka clusters (connection test by step, watched
  topics, teams, a write-only password) and host agents (a token shown once, revoke, retire, and
  the install command and configuration for the chosen options). An incident page lists the
  affected hosts, clusters, brokers, consumer groups, devices and databases with links to their
  screens and names its teams; the incident list marks incidents without an application as
  infrastructure. The alert template drawer groups templates by kind (application, database,
  host and nginx, EC2, Kafka, MSK, network), and the audit log names the host token, Kafka
  cluster and AWS account events.

- Database area screens (docs/26, ADR-0011 C-326). Databases (`/databases`) becomes the area's
  overview: a status band (critical, warning, collection failed, ok, not monitored) that filters
  the list, a shortcut to the longest blocking lock, the ten busiest databases by database or wait
  group with their alert bands, and a 24-hour change band. The list follows the global time range
  and adds alert, status, long-running and blocked columns and a load trend. Live sessions
  (`/databases/live`) shows every database's elapsed-time buckets, snapshot age, root blockers with
  their lock chain, statements running over 30 seconds and idle-in-transaction sessions, paused or
  at a past moment up to 15 days back. Queries (`/databases/queries`) lists normalized queries across
  databases (split by database, grouped by engine, server, database name or user, the rest in one
  "Other" row) and a samples view across databases with facets and percentiles. One database's
  overview gets its alert band, a previous day or week comparison line (`cmp`), a change button and
  a replication lag figure; a plan changes tab shows each changed query's plans before and after
  with a latency verdict. The overview screen gets a database line, and the SQL lock wait marker of
  an application that calls a monitored database opens its live sessions. New reads
  `GET /api/v1/databases/dbm/fleet/{status,load,live,queries,samples}` and
  `GET /api/v1/databases/{id}/dbm/{plan-changes,alert-bands}`; hidden databases are left out of
  every row, count and total.
- Network area screens (docs/26, ADR-0011 C-327). The Network area has seven menu items: Overview
  (`/network`: tiles for devices, down, not answering SNMP, critical links down, collection errors
  and traps, problem devices with their location, problem links and maps, refreshed every 15
  seconds), Devices (`/network/devices`: grouped by site or type, open alert and location columns,
  up to 10 saved views per user), Interfaces (`/network/interfaces`: every device's interfaces,
  problems first, quick filters down, critical, utilization, errors, slow speed, flapping), Topology,
  Events (`/network/events`: state events, traps and network alerts in one stream with an "at
  least" severity filter, a bar whose bins add up to the listed rows, and a trap view with its
  varbind side panel), Server rooms and Performance (`/network/performance`: top 11 metrics and a
  capacity tab with the expected day each interface reaches 80% and 90%, from a least-squares fit
  of daily p95). A device gets a context band (open alerts, recent changes, rack position, neighbour
  states), a Connection tab (impact, mini map, neighbours, manual links, dependencies), a Ports tab
  and one merged events stream. The all-applications daily and weekly reports (screen and mail) get
  a network section (device and critical link availability, down counts, least available devices,
  busiest links). New reads under `/api/v1/network/` (`overview`, `interfaces`, `events`,
  `events/stats`, `performance/top`, `performance/capacity`, `devices/{id}/context`); an events
  `device` filter naming a hidden or unknown device answers 404.
- Topology tools (docs/26 section 3.3, ADR-0011 C-327). Pick a device to see what it takes down
  (`GET /api/v1/network/topology/impact`: the root, the reason, affected and unmanaged devices, a
  hidden count and the links to highlight). Operators draw manual links between devices and
  interfaces for connections without LLDP or CDP (`/api/v1/network/topology/manual-links`, up to
  5,000, audited, an observed link wins and the manual link shows "Observed"). Saved maps take area
  boxes in six colours, text boxes, sub-map nodes that show the other map's worst state, and a
  per-map utilization label switch; the map editor selects by range, undoes 100 steps and saves once
  (PG V044).
- Server-room editor v2 (docs/26 chapter 4, ADR-0011 C-328). Editing a room or a rack is a session:
  changes collect in a draft with 100 steps of undo and are saved at once with
  `POST /api/v1/facility/rooms/{id}/batch` (up to 500 operations) or
  `POST /api/v1/facility/racks/{id}/batch` (up to 200), in one transaction that checks the final
  layout and writes one audit row; "Check" is a dry run and a conflict shows mine against the
  stored object with "Apply mine again" or "Discard". New drawing tools: rack rows with name
  patterns, room templates, drag-to-draw aisles, walls, cooling, UPS, pillars, doors and PDUs,
  resize handles (structures 1 to 60 by 1 to 40 cells), multi-select with keyboard moves, copy and
  duplicate with numbering, and a property panel. A layout CSV (export, file or pasted table, up to
  2,000 rows) goes into the draft. Built-in device types, an unplaced entities panel
  (`GET /api/v1/facility/unplaced`) and a find that highlights the rack and unit
  (`GET /api/v1/facility/search`).
- Database area analysis (docs/26, ADR-0011 C-326). Three new screens under Databases: Changes
  (`/databases/events`: role changes, plan cost changes, setting changes, deadlocks, collection
  status, cloud events, deployments of calling applications and database alerts of every database
  in scope, newest first, with a severity density band that narrows the list), Analysis
  (`/databases/analysis`: a day hour by hour with the peak and an hour's top queries and most
  blocked snapshot, this period against the same time last week, yesterday or another period by
  database, query and calling application, and the queries whose plan changed with both plans side
  by side) and Recommendations (`/databases/recommendations`). Recommendations are now stored
  (PG V043): each check result keeps when it was first and last seen, open ones until they stop
  applying, resolved ones for 90 days; a nightly job deletes older resolved rows
  (`argos.ops.dbm-recommendation-cleanup.cron`, default `0 20 4 * * *`, and `.enabled`, default
  true). One database's screens add the previous period of its queries list (share and average
  latency change), the most blocked minutes of the sessions history, the calling applications'
  JDBC pools and issues, a query's plans side by side and its blocking history, and a session's
  neighbouring snapshots with the sessions it waits for and those waiting for it. A running
  transaction in SQL opens its database sessions, and an incident's timeline lists the events of
  the databases it touches. New reads under `/api/v1/databases/dbm/fleet/` (`events`,
  `recommendations`, `analysis/day`, `analysis/compare`, `analysis/plan-changes`) and per database
  (`dbm/activity/most-blocked`, `dbm/queries/previous`, `dbm/queries/{signature}/blocking`,
  `dbm/sessions/{sessionId}/around`, `dbm/services/jdbc`), plus
  `GET /api/v1/apps/{appId}/active/{txId}/db-sessions`; all follow database visibility.
- Network topology map and server-room views (docs/25, ADR-0011 C-322). The Network screen gets
  Topology and Facility tabs. The topology map (`GET /api/v1/network/topology`) draws physical links
  from LLDP and CDP neighbours, merged from both ends, with one-sided links, parallel bundles,
  unmanaged neighbours and operator-defined dependencies; a link shows down, high utilisation
  (threshold 50 to 99 percent, default 80) or ok from the interface state and rates, never by colour
  alone. Saved maps (up to 100) keep their scope and node positions with optimistic versions (409
  `version_conflict`); devices a viewer may not see are left out and only counted. The server-room
  view models sites, rooms on a grid, racks (1 to 60U) with structures and rack items (U position,
  face, linked device, host or database) with live status and metrics, a port panel, a locate API
  and a CSV import of up to 2,000 rows with a dry run. Four dashboard widgets (`network_topology`,
  `facility_room`, `facility_rack`, `status_grid`, the last backed by `GET /api/v1/status-grid`) and
  a TV mode (`?tv=1`, `/dashboards/tv?ids=&interval=`) for wall displays. Reading needs a viewer,
  editing an operator; changes are audited (`TOPOLOGY_MAP_CHANGED`, `FACILITY_CHANGED`,
  `FACILITY_IMPORTED`). New tables (PG V040).
- Database Monitoring v1 completion (ADR-0011 C-323). Replication roles (`db_role`: primary,
  replica, writer, reader) for PostgreSQL, MySQL, SQL Server and Oracle, with role changes
  (failovers) as events that survive a server restart; clusters expand to their members in the
  database list. Six alert templates (replication stopped; SQL Server database state, availability
  group health and failover, blocked processes and failed auto-parameterisation; role change; new
  high-impact recommendation) and a recommended-rules endpoint (`GET` and `POST .../apply` under
  `/api/v1/admin/databases/recommended-rules`). Plan cost change alerts per query signature with a
  link to the query. Index recommendations: SQL Server missing indexes, PostgreSQL missing
  indexes behind expensive sequential scans, Oracle 12.2+ unused indexes. MySQL JSON plan format 2.
  Screens: an events tab (role changes, plan cost changes, cloud events), top queries grouped by up
  to three tags, caller services with request rate, error rate, latency and recent deploys, a sample
  explorer with facets, a SQL Server deadlock graph with an equivalent table, and a recommendations
  tab that is always shown. New tables (PG V041).
- CloudWatch collection for Amazon RDS and Aurora databases (docs/21 section 5.4). A database
  target of variant `aws_rds` or `aws_aurora` takes a `cloudwatch` object: an IAM access key
  (`access_key`, the secret access key write-only in a master key envelope, never in an answer, an
  audit row or a log line, the key id shown masked) or the server's instance profile or container
  credentials (`instance_role`, only when chosen), an optional role to assume with an external id,
  the RDS instance identifier and the interval (60 to 3600 seconds, default 60). The server reads
  the AWS/RDS metrics (CPU, freeable memory, swap, disk queue depth, free storage, IOPS, latency,
  throughput, network, connections, replica lag, burst and CPU credits, transaction IDs, Aurora
  cluster volume) with `GetMetricData` into the generic metric store as `aws_rds_*` of the database
  entity, and the RDS events with `DescribeEvents` as Database Monitoring events (`type=aws_event`
  with category and message, Multi-AZ failovers included). It calls only the AWS endpoints of the
  target's region, only read operations, through the configured proxy. Failures show as the
  `cloudwatch` item of the collection status with a reason code and a hint (missing permissions
  named). `POST /admin/integrations/targets/test-cloudwatch` tests access before saving (caller
  identity, instance, one metric, events). New settings `argos.integrations.cloudwatch.enabled`,
  `.max-metrics-per-day` (default 1,000,000), `.max-metrics-per-target-per-day` (default 50,000),
  `.proxy`, `.connect-timeout` and `.request-timeout`; new table `integration_cloudwatch` (V042).
  Two managed database recommendations (`disk_queue_depth`, `low_storage`) and two manual alert
  templates (`db_aws_resources`: CPU, freeable memory and free storage; `db_aws_events`: failover,
  failure and low storage events). The server bundles the AWS SDK for Java v2 (Apache-2.0): the
  CloudWatch, RDS and STS clients on the JDK HTTP client.

- Notification channels for Microsoft Teams, Telegram, SNMP traps and templated webhooks
  (ADR-0011 C-315 to C-318). Teams receives an Adaptive Card 1.4 (title colored by severity,
  facts, up to 10 alert lines, buttons to open and acknowledge, at most 28 KB). Telegram sends
  plain text with `sendMessage` (warnings silent by default, own Bot API server possible); the bot
  token is part of the request path only and is never logged or shown. SNMP traps go to an EMS as
  SNMPv2-Trap or InformRequest, SNMPv2c or SNMPv3 (authPriv with SHA-256 and AES-128 by default;
  MD5, DES and noAuthNoPriv are refused, SHA-1, authNoPriv and v2c are saved with a warning), with
  the variables of the new `docs/snmp/ARGOS-ALERT-MIB.txt` under a configurable base OID
  (default `1.3.6.1.4.1.32473.1`, the documentation enterprise number until the project has its
  own), the server's SNMP engine ID (`ndm.engine_id`, shown on the channel screen) and its boot
  counter `snmp.engine_boots`; the server only sends, from an ephemeral UDP port on
  `argos.alert.snmp.bind-address`. Templated webhooks connect SMS and messenger relays without a
  built-in vendor: `POST` or `PUT`, a JSON, form or text body from `{{name}}` and `{{name|N}}`
  only (every value escaped for the format, a JSON variable only inside a string, checked at save
  with hostile sample values, at most 8 KiB of template and 16 KiB rendered), up to 10 headers
  whose values can be marked secret, one request per alert if wanted, an optional success text
  and an optional signature. `POST /alerts/channels/template-preview` renders a template with
  fixed sample values without sending it. Test sends of the new types use fixed sample values in
  the real format. The four types retry only HTTP 408, 429 and 5xx, connection failures and
  time-outs, and wait for a `Retry-After` (Telegram `retry_after`) of at most 30 seconds.

- JDBC resource issues (ADR-0011 C-309 to C-312): the agent follows every pooled connection it
  sees handed out until it is closed and reports connections not closed by the end of their
  transaction (or garbage collected without close), statements and result sets left open at
  return, writes returned to the pool without commit or rollback (XA and JTA data sources left
  out), statement executions that read at least `jdbc.fetch.excess-rows` rows and connections
  held longer than `jdbc.leak.held-threshold-ms`, also outside a transaction
  (`JDBC_LEAK_SUSPECTED` event, at most one a minute). Issues of a transaction become
  `JDBC_ISSUE` steps (at most 8, with the acquisition stack after a leak of the pool) and the
  transaction flag `jdbc_issues`; every issue counts in `jdbc_resource_issues_total{kind,pool}`,
  connections held too long now in `jdbc_connections_held_long{pool}`. New agent keys
  `jdbc.leak.enabled`, `jdbc.leak.held-threshold-ms`, `jdbc.leak.capture-stack`,
  `jdbc.leak.commit-missing.enabled`, `jdbc.leak.commit-missing.ignore-pools`,
  `jdbc.leak.profile-per-minute` and `jdbc.fetch.excess-rows` (all remotely changeable by
  default: `remote-config.allow` now includes `jdbc.leak.**` and `jdbc.fetch.*`). The server
  announces the feature `jdbc_issue_step` and stores the steps (ClickHouse V008:
  `xlog.jdbc_issues`, `profile_step.type` `JDBC_ISSUE`); the XLog push carries `jdbc_issues`.
- Network device monitoring core (ADR-0011 C-307): register network devices by IP address (single,
  CSV import of up to 500 rows with a dry run, or discovery of administrator IPv4 ranges) and poll
  them read-only with SNMP v2c and v3 (authPriv by default; SHA-2 authentication, AES-128 and the
  Blumenthal and Cisco AES-192/256 key extensions as separate names). SNMP credentials are stored
  apart from devices, encrypted with the master key, write-only in the API and never sent outside
  their address scope. Seven collection items (reachability, TCP ping, interface state, interface
  counters, profile health metrics, inventory, LLDP/CDP topology) write `snmp_*` metrics for
  devices and monitored interfaces: 64-bit-first bandwidth and utilisation, errors and discards,
  the admin x oper interface status, change-based link down, flaps and speed degradation, CPU,
  memory, sensors, BGP, HA and UPS from the device profile. Devices and monitored interfaces are
  entities (`network_device`, `network_interface`) with the reserved tags `device`,
  `device_namespace`, `device_vendor`, `device_type` and `interface`, visible to administrators,
  `all` users and assigned teams. 17 alert templates, applied on request through
  `GET/POST /api/v1/admin/network/recommended-rules` (16 recommended; the selected-trap template
  only when named), and four default inhibition rules: device down, link down, SNMP not
  answering, and topology (an upstream device down holds the down and SNMP alerts of the devices
  that depend on it through the administrator dependencies, up to 8 levels). Interface lists carry
  the last computed rates and sort by utilisation, traffic or errors; interface details carry
  their availability; device events filter by interface; discovery ranges take a UDP port.
  `GET /api/v1/network/summary` counts the traps of the last hour on the devices the caller can
  see (`traps_1h`, null while trap reception is off). Discovery treats an address as a duplicate
  when its engine ID, its address in the namespace, or its sysName and chassis serial number match
  a registered device; a discovered device made inactive after 7 days down is polled again when a
  later run finds it; an inventory larger than one poll's varbind cap keeps the stored interfaces,
  addresses and hardware. The runner keeps about 64 KiB per device with 100 interfaces. Metric
  pickers list up to 150,000 entities, so 100,000 interfaces fit. New settings `argos.ndm.*`;
  self-metrics `argos_ndm_*`. The generic metric store now keeps up to 600,000 active series (was
  200,000).
- Built-in SNMP device profiles for network device monitoring (ADR-0011 C-307): 12 standard
  profiles (system, interfaces, IP addresses, HOST-RESOURCES, net-snmp UCD, ENTITY and
  ENTITY-SENSOR, BGP4, UPS-MIB, LLDP, CDP and a generic fall-back) and 19 vendor profiles (Cisco
  IOS/IOS XE, NX-OS and ASA, Juniper Junos, Arista EOS, HPE ArubaOS-Switch, AOS-CX, Aruba
  controllers, HPE Comware, FortiGate, PAN-OS, Check Point, F5 BIG-IP, Dell iDRAC and OS10,
  Synology DSM, APC UPS, printers and DASAN) that read CPU, memory, storage, temperatures, fans,
  power supplies, modules, sessions, HA state and failovers, BGP peers, UPS and printer supplies
  with normalized names and states. Profiles use numeric OIDs only; MIB object names appear only
  as attribution. A vendor table names devices from their enterprise number (109 IANA numbers,
  Korean vendors included), and trap definitions give names, severities and masked personal
  varbinds for the standard traps and the main Cisco, Juniper, Fortinet, F5 and APC traps.
- SNMP trap and inform reception for network device monitoring (ADR-0011 C-307): an off-by-default
  UDP listener (`argos.ndm.trap-bind`, `argos.ndm.trap-port`, 9162 in the container) switched on
  and off at once from `PUT /api/v1/admin/network/traps/settings` (audited as
  `NDM_TRAP_SETTINGS_CHANGED`; retention 7 to 90 days, 30 by default). SNMPv1 and v2c traps are
  accepted from credentials marked for trap use whose community and address scope match, SNMPv3
  traps and informs with authentication (authNoPriv is stored but flagged); informs are answered
  only to authenticated senders, with Argos's engine ID (shown on the settings) as the
  authoritative engine, whose boot counter is read from `snmp.engine_boots`. Packets are checked
  before decoding (size, per-source and global rates, varbind limits, a bounded queue), unknown
  communities and users get no answer. v1 traps are converted as in RFC 3584. A trap is matched to
  a device by v3 engine ID, v1 agent address, `snmpTrapAddress.0` or source address (the Docker
  gateway address is recognized and skipped); unmatched traps are kept for administrators with a
  list of top unmatched sources. Built-in, operator (`argos.ndm.trap-dir`) and administrator
  definitions (`/api/v1/admin/network/traps/overrides`: severity or ignore) name traps and their
  varbinds; personal varbinds are stored as `****`, others masked by default. Repeats within 60
  seconds are stored once plus one summary row. Traps are stored in ClickHouse (V009
  `ndm_trap`, writer buffer of 60 seconds and 50,000 rows while ClickHouse is away), counted as
  `snmp_trap_count{trap,severity}` for alerts, and coldStart/warmStart, linkDown/linkUp and
  configuration-change traps trigger a reboot event, an immediate interface state poll or an
  inventory refresh. `GET /api/v1/network/traps` (filters, cursor) and `/traps/{id}` (varbind
  table) follow the device visibility. Compose: the overlay `compose.snmp-traps.yaml`
  (`ARGOS_SNMP_TRAPS=true`, `ARGOS_SNMP_TRAP_BIND`, `ARGOS_SNMP_TRAP_PORT`, 162/udp by default)
  publishes the port; `smoke.sh` accepts the UDP port only with the overlay. PostgreSQL V037
  `ndm_trap_overrides`; self-metrics `argos_ndm_traps_total{result}` and `argos_ndm_trap_queue_depth`.
- Network device screens (ADR-0011 C-307): the infrastructure area opens with one menu item,
  Network (dashboards now start folded so that the 1366x768 menu still fits). `/network` lists
  the visible devices worst first under summary tiles (total, down, not answering SNMP, critical
  links down, collection errors, traps in the last hour; a tile filters, down devices are
  shortcuts), with state, address, vendor and model, CPU, memory, uptime, interfaces down, response
  time, last poll and teams; filters, search, sort and the team filter live in the URL and the
  page refreshes every 15 seconds. A device opens on tabs: overview (charts, availability over 24
  hours, 7 and 30 days, the five busiest interfaces, latest events), interfaces (slow links,
  critical links, why an interface is not monitored, utilisation, errors; administrators set the
  expected speed and metric groups), hardware tree, LLDP/CDP neighbours, events, metrics,
  settings (administrators) and collection state with each reason and hint in words. An
  interface has its own page with rates, utilisation, errors, a state timeline with flaps and its
  availability. `/network/traps` lists traps with their varbind table (unmatched traps, the
  listener and rewritten source addresses for administrators only) and `/network/profiles` the
  profiles with their problems. Administration › Network devices registers devices with a
  connection test that names the failing step and suggests the other AES key extension, imports
  CSV after a dry run, keeps SNMP secrets write-only (nothing typed stays in the page, the browser
  storage or the URL once the form closes), warns about weak protocols, shows a discovery range's
  address count and estimated time before it runs, copies the trap engine ID, sets trap retention
  and severity overrides, edits upstream devices and creates the recommended network alert rules.
  The overview shows one network line when the user sees network devices. Strings sent by devices
  are shown as text only.
- Network devices assigned to teams (ADR-0011 C-307 PD-5): an administrator picks up to 16 teams
  for a device in its form, on the device's settings tab, through `teams` (team ids) on
  `POST`/`PUT /api/v1/admin/network/devices` or the optional CSV column `teams` (team names
  separated by `;`; an unknown team refuses the row, in the dry run too). Members of those teams
  see the device, its interfaces and its traps at once; the device change audit carries the team
  ids before and after. A team's database list (`PUT /api/v1/admin/teams/{id}/entities`) no
  longer removes the team's devices, and Administration › Teams shows how many devices a team has
  with a link to `/network?team=<name>`.
- Running SQL and external calls on the active transactions screen (ADR-0011 C-319): a
  segment `All | Running SQL | Running external calls` (`view=all|sql|http` in the URL) lists
  what is stuck right now. Running SQL shows how long the current statement has run, its stage
  (executing, reading N rows of the result, waiting for a connection), the statement, the
  database, the request's time and how many SQL statements it has run so far ("N+1 suspected"
  from 20); running external calls show the host and `METHOD /path` (no query string). Both can
  be grouped by statement or host. Opening a row shows the normalized SQL and, when the
  instance collects them, its bind values with the mode; values of the `full` mode need the
  `pii.view` permission (audited `SENSITIVE_VIEW` type `active_binds`), everyone else sees
  "permission needed". Bind values are never in the list, the WebSocket push or the server log.
  "Profile so far" (operators and administrators) asks the agent for the steps a running
  transaction has recorded so far, shown with running steps marked; it is the new command
  `active_profile` (closed list, 1-second cooldown, result stored encrypted for 30 days). New
  state `FETCH` (reading the rows of a query). The agent sends the step time, target, rows read,
  call path and SQL count with each active snapshot (bind values only when
  `capture.sql-parameters` is not `masked` and the step has run `active.detail-min-ms`, a new
  remotely changeable key, default 1,000 ms); `GET /apps/{appId}/active` gains `step_elapsed_ms`,
  `step_target`, `step_rows`, `http_detail` and `sql_count`, and the new
  `GET /apps/{appId}/active/{txId}` returns one running transaction with its SQL and bind values.
  Older agents leave the new fields out and the screen says so.

- Alert sound and desktop notifications in the browser (ADR-0011 C-313, C-314): with an Argos tab
  open, new alerts can play a short tone (a two-beep warning, an alternating critical alarm, an
  optional rising chime when an alert resolves) and show a desktop notification that opens the
  alert when clicked. Each user sets it in their account ("Alert sound and desktop
  notifications": sound on or off, lowest severity, repeat of an unacknowledged critical alert
  every 30 seconds, 1 or 5 minutes, volume with a test button, resolved chime, desktop
  notifications with their own lowest severity, all visible applications or only the user's
  teams), stored by the new `GET` and `PUT /api/v1/auth/me/preferences` (known keys only, at most
  4 KiB). Alerts held by a maintenance window or an inhibition stay silent, and only alerts of
  applications the user may see arrive. With several tabs open only one sounds and notifies. A
  speaker button next to the alert bell mutes this browser only; while the browser blocks audio
  until the page is clicked, a "Click to enable sound" pill appears. The kiosk badge shows the
  sound state and the number of unacknowledged critical alerts, repeats their alarm until they
  are acknowledged, and `alert_sound=on|off` in the kiosk URL overrides the user's setting for
  that screen. Tones are made by the browser (no sound files); there is no service worker and no
  push service, so nothing sounds while no Argos tab is open. The WebSocket `alert` push now also
  carries `from_state`, `held_by_maintenance` and `inhibited_by`.

- Database monitoring core and API (ADR-0011 C-306): what the engine collectors read is stored
  and computed on the server. Statement statistics become per-window increases (resets,
  recreated rows and server restarts never give negative or doubled values), the 200 queries
  with the most time per window keep their rows and the rest is summed into an "other queries"
  row so totals stay whole; 15 days raw, 90 days per minute, 400 days per hour. SQL texts,
  plans and deadlock reports are stored only with their literals masked (the original text and
  bind values are never kept); the same statement from PostgreSQL, MySQL, SQL Server, Oracle and
  the Java agent gets one query signature. Active sessions keep 15 days with blocking chains and
  root blockers; client addresses follow the IP collection mode (masked by default); settings
  whose name says they hold a secret are stored as `****`. New `db_*` metrics (load per wait
  group, blocked sessions, longest block, longest query, idle in transaction, plan cost
  regressions) and seven database alert templates (connections near the limit, replication lag,
  blocked sessions, long-running queries, idle in transaction, deadlocks, plan cost change).
  Agent SQL statements link to the database query they run as when the application's service
  uses that database. Recommendations include unused and duplicate indexes and, for SQL Server,
  the optimizer's missing index suggestions with their columns and expected gain. New read API
  under `/api/v1/databases/{entityId}/dbm/*`,
  `/api/v1/databases/dbm/summary`, `/api/v1/apps/{appId}/sql/dbm-links` and the setup SQL at
  `/api/v1/admin/integrations/install-sql` (docs/14 section 4.26).
- Database monitoring screens (ADR-0011 C-306): a monitored database at `/databases/:entityId`
  opens on twelve tabs (overview, queries, active sessions, blocking, waits, metrics, plans,
  deadlocks for SQL Server, calling services, settings, recommendations when the server has some,
  collection state) with a facts line (version, address, hosting, reduced collection items). The
  overview shows load stacked by wait group (click or Enter on a step opens that activity
  snapshot), connections against the limit, throughput, latency and blocked sessions. Active
  sessions "Now" refresh every 10 seconds and say when they last refreshed; a failing or stale
  refresh is shown as such, never as current data; blocked sessions show the lock chain with the
  root blocker first. New pages for one query (`/databases/:entityId/queries/:signature`: totals,
  charts, plans as a tree with each node's share of the cost, samples, the services that run it)
  and one sample (`/databases/:entityId/samples/:sampleId`). The database list adds load by wait
  group, average latency, throughput, blocked ratio, connection usage and collection state of the
  last 15 minutes, and tag and calling-application filters. SQL statistics and transaction SQL
  steps link to the query page when database monitoring knows the statement. The collection tab
  and the registration form show the setup SQL of the engine, hosting and version with the
  reason for each step and a copy button; the password is never entered in Argos. Execution plan
  XML is read without the browser's DOM parser.
  The recommendations tab lists eight kinds (long-running query, high-impact blocker, many rows,
  missing index, unused index, duplicate index, temp spill, query regression), most severe first,
  with their evidence and a kind filter. SQL Server queries can be shown by stored procedure,
  function and trigger; Oracle sessions (`sid,serial#`) open as samples; a plan document the
  screen cannot read is drawn from the server's plan node rows. Tabs whose data covers a shorter
  period than the chosen range (samples 24 hours, blocking and waits 15 days, deadlocks 30 days)
  show the newest part and say from when. The overview adds total calls, errors and rows.
- PostgreSQL database monitoring collector (ADR-0011 C-306), PostgreSQL 9.6 to 18, self-hosted,
  Amazon RDS and Amazon Aurora: six items over the read-only monitoring connection,
  `pg_query_metrics` (pg_stat_statements per statement and user every 10 s, normalized texts at
  most 1,000 per poll), `pg_activity` (sessions, waits and blocking chains every 10 s),
  `pg_plans` (JSON plans through the setup's `argos.explain_statement` function, at most 1 per
  second, `GENERIC_PLAN` of normalized texts on 16+), `pg_metrics` (`postgresql_*` metrics named
  after the Datadog integration plus the common `db_connections_used`, `db_connections_max`,
  `db_connection_usage`, `db_deadlocks` and `db_replication_lag_seconds`), `pg_settings`
  (pg_settings every 10 minutes, secrets masked) and `pg_indexes` (indexes, scans and sizes every
  hour). The setup SQL (`GET /api/v1/admin/integrations/install-sql`, vendor `postgresql`) is
  written per version and variant: a non-superuser read-only account with role-level timeouts,
  `pg_monitor` (9.6: SECURITY DEFINER functions), `pg_stat_statements`, and an EXPLAIN function
  owned by a role without login that plans only plain queries and refuses statements that could
  run user code. Missing privileges or settings degrade an item with a reason code and the SQL to
  run (`pg_stat_statements_missing`, `pg_stat_statements_not_loaded`, `pg_monitor_missing`,
  `pg_query_size_small`, `pg_explain_function_missing`, `pg_explain_function_unsafe`, and more).
  The collector spends at most 1% of each target's time (`collection_throttled`) and redacts
  password literals from statement texts.
- MySQL database monitoring collector (ADR-0011 C-306), MySQL 5.6 to 9.x (8.4 LTS included),
  self-hosted, Amazon RDS for MySQL and Amazon Aurora MySQL; MariaDB as far as it goes (outside the
  formal range, what works is listed in the collector's capability table): six items over the
  read-only monitoring connection, `mysql_query_metrics` (the Performance Schema digest table every
  10 s: calls, time, errors, rows sent, affected and examined, lock time, temporary tables, sorts,
  full scans and joins, missing indexes, CPU time on 8.0.28+, with the sample statement on 8.0 or
  the normalized digest text; a full digest table is reported, `mysql_digest_table_full`, and its
  catch-all row counted as other queries), `mysql_activity` (busy sessions and open transactions
  every 10 s with wait groups, row lock and metadata lock blocking chains), `mysql_plans` (JSON
  plans of the statements the server shows, at most 1 per second, in JSON format version 1 also on
  MySQL 9.x), `mysql_metrics` (`mysql_*` status, InnoDB, deadlock, replica and Aurora metrics plus
  the common `db_*` metrics; `db_deadlocks` also counts the deadlocks that MySQL 5.6 and 5.7 leave
  out of their own counter, from the time of the latest deadlock in `SHOW ENGINE INNODB STATUS`),
  `mysql_settings` (global variables every 10 minutes; on 8.0 with their source and pending
  restarts; secret-looking variables without value) and `mysql_indexes` (index definitions, use
  since start and size every hour). The setup SQL (vendor `mysql`) is written per version and
  variant: an account limited to 3 connections with `PROCESS`, `REPLICATION CLIENT` and `SELECT` on
  `performance_schema` only, the consumers to turn on (with the my.cnf lines or, on RDS and Aurora,
  an optional event), `REFERENCES` per application schema for index definitions, and EXPLAIN
  procedures owned by a locked account that may only read the listed schemas: they plan one plain
  SELECT and refuse anything else, stored functions and views included. Missing privileges or
  settings degrade an item with a reason code and the SQL to run (`mysql_performance_schema_off`,
  `mysql_consumer_disabled`, `mysql_process_missing`, `mysql_explain_procedure_missing`,
  `mysql_text_length_short`, `mysql_metadata_hidden`). MySQL Connector/J is not shipped (GPL): put
  8.0.x (for 5.6 and 5.7) and 9.x (for 8.0 and later) into the driver directory. The collector
  spends at most 1% of each target's time and replaces password literals in statement texts
  (`IDENTIFIED BY '...'`, `PASSWORD('...')`, `MASTER_PASSWORD = '...'`) with `****`.
- SQL Server database monitoring collector (ADR-0011 C-306), SQL Server 2012 to 2025, self-hosted
  and Amazon RDS: seven items over the read-only monitoring connection, `sqlserver_query_metrics`
  (the plan cache every 60 s: calls, time, rows, CPU, reads, writes, memory grants, spills, the
  stored procedure each statement belongs to and the procedures as whole modules; Query Store is
  not needed), `sqlserver_activity` (sessions, waits, blocking chains and sessions idle in a
  transaction every 10 s), `sqlserver_plans` (the cached Showplan XML with its plan hash, never
  compiled or run), `sqlserver_deadlocks` (each `xml_deadlock_report` once, from the setup's
  optional `argos_deadlocks` session or `system_health`), `sqlserver_metrics` (`sqlserver_*`
  performance counters, waits, file IO, database state and log use, backup age, Always On queues
  and lag, plus the common `db_*` metrics), `sqlserver_settings` (configuration options with
  pending changes and database options every 10 minutes) and `sqlserver_indexes` (index use and
  size, and the optimizer's missing index suggestions, every hour). The setup SQL (vendor
  `sqlserver`) grants only `VIEW SERVER PERFORMANCE STATE` (2022 and later; before: `VIEW SERVER
  STATE`), `VIEW ANY DEFINITION`, `CONNECT ANY DATABASE` and `SELECT` on `msdb.dbo.backupset`; a
  missing permission degrades items with a reason code and the GRANT to run
  (`sqlserver_server_state_missing`, `sqlserver_definition_missing`, `sqlserver_xe_session_missing`).
- Oracle database monitoring collector (ADR-0011 C-306), Oracle 11g Release 2 to 23ai, non-CDB,
  CDB and pluggable databases, self-hosted and Amazon RDS for Oracle: six items reading only base
  views granted one by one, never a licensed option (no ASH, AWR, SQL Monitor or metric views, no
  `SELECT_CATALOG_ROLE`; C-298): `oracle_query_metrics` (`V$SQLSTATS` every 60 s with wait-class
  times, parse calls and IO bytes), `oracle_activity` (its own `V$SESSION` samples with wait
  groups, `SID,SERIAL#` blocking chains and sessions idle in a transaction every 10 s),
  `oracle_plans` (the `V$SQL_PLAN` rows a statement ran with, as JSON), `oracle_metrics`
  (`oracle_*` system statistics, wait classes, limits, sessions, SGA and PGA, tablespaces, Data
  Guard lag, plus the common `db_*` metrics), `oracle_settings` (parameters with their source and
  pending restarts) and `oracle_indexes` (indexes with key columns and size). The setup SQL (vendor
  `oracle`, run as `SYS AS SYSDBA` or, on RDS, the master user) creates a profile-capped account with only `CREATE SESSION` and `SELECT` on the allowed
  views, as a local user per pluggable database or a `C##` common user from the root; reason codes
  `oracle_view_access_missing`, `oracle_timed_statistics_off` and `oracle_index_scope_limited`
  name the missing grants. The Oracle JDBC driver is not shipped (the operator's driver directory).
  Both collectors spend at most 1% of each target's time and replace password literals in
  statement texts (`PASSWORD = '...'`, `IDENTIFIED BY ...`) with `****` before anything leaves them.
- Database monitoring targets (ADR-0011 C-287, C-295 (4)): administrators register PostgreSQL,
  MySQL, SQL Server and Oracle servers (self-hosted, Amazon RDS, Amazon Aurora) under
  Administration > Database monitoring (`/admin/integrations`) and `/api/v1/admin/integrations`
  (targets CRUD, a dry connection test of unsaved values, per-item health, the JDBC drivers, the
  collection items), at most 200, one per server instance. A server-embedded runner keeps one
  read-only connection per target with the vendor's statement and lock timeouts, runs the items
  of a target one after another, at most 8 targets at a time, retries after 5 seconds doubling to
  5 minutes, reports each item as ok, warning, critical or unknown with a reason code and a fix
  hint, writes the gauge `argos_integration_status` (label `item`) and registers the DATABASE
  entity (tag `db_variant`; the catalog computes `db_vendor` and `db_instance`); an Aurora or
  RDS target with a cluster identifier also registers the cluster entity, `member_of` and its
  endpoints as aliases. Stage 1
  collects the item `connection` (connect and server version) for PostgreSQL 9.6+, MySQL 5.6+,
  SQL Server 2012+ and Oracle 11g+; the collector SPI (`io.argos.server.integrations.spi`) is
  plain Java so the runner can later run outside the server. New PostgreSQL table
  `integration_targets` (V030), settings `argos.integrations.enabled`,
  `argos.integrations.driver-dir` (default `/data/drivers`) and `argos.integrations.work-dir`, and
  audit events `INTEGRATION_TARGET_CREATED`, `_UPDATED`, `_DELETED` and `_TESTED`.
- JDBC drivers for database monitoring: the SQL Server driver (mssql-jdbc 13.4, MIT) now ships
  with the server next to the PostgreSQL driver. MySQL Connector/J and Oracle ojdbc are never
  shipped: operators put their jars into the driver directory (Compose: `./drivers`, bound
  read-only), several versions per vendor; each target uses the newest driver that supports its
  server version or one selected for it, and the drivers panel shows each jar's version, SHA-256
  and supported server versions.
- `GET /api/v1/databases/{entityId}/monitoring`: whether a database (or an AWS cluster through its
  instances) is monitored, its last connection check and the status of each item, for everyone
  who may see the database (no account, address or driver details).

- Metric query alert rules (ADR-0011 C-292, C-295 (3)): the new rule metric `metric_query`
  evaluates a query of the generic metric store (metric name, tag and label filters, an
  aggregation over the window and one across the series of a group, up to 4 group-by keys) every
  60 seconds and keeps one alert per group (up to 500 groups per rule, 200 metric query rules).
  The group values become labels of the notification, so notification policies, inhibition,
  maintenance windows, escalation, renotification and incidents work as for every other rule;
  the alert history, the event list, the active alerts and the `{{group}}` message variable show
  them. A group that stops reporting gets the rule's no-data handling and resolves
  (`target_gone`) after 24 hours while other groups report. A failed query changes no alert: the
  rule shows its evaluation state (`pending`, `ok`, `no_series`, `group_limit`, `rule_limit`,
  `error`) in `GET /alerts/rules` and the rule editor. New PostgreSQL columns
  `alert_states.group_values` and `alert_events.group_values` (V031).
- Rule editor: a metric query section with metric, filter key and value and group-by suggestions
  from the metric catalog, both aggregations, and a preview that draws one line per group and
  names the group of each firing. The rule list groups the metric query rules and shows each
  rule's queried metric and evaluation state.
- Default template `db_status` ("Database status", applied only when chosen): the integration
  health metric `argos_integration_status` per `db_instance`, warning at 1 and critical at 2 (an
  unknown status counts as critical).

- Entity catalog (ADR-0011 C-288, C-289, C-295 (1), C-301): every monitored thing is an entity
  (service, instance, host, database) with tags and relations, kept in memory and written behind
  to the new PostgreSQL tables `entities`, `entity_sources`, `entity_tags`, `entity_relations`,
  `entity_aliases` and `team_entities` (V028). Agent Hellos register the application, the
  instance and its host (`instance_of`, `runs_on`; an instance that moves to another machine
  follows it); the agents' JDBC targets register the databases an application uses (`uses`;
  PostgreSQL, MySQL/MariaDB, SQL Server and Oracle; a loopback address counts as the agent's own
  machine). Applications, instances and JDBC targets that existed before the upgrade are filled in
  at start-up and reconciled every 10 minutes. Hosts and databases nobody has seen for 90 days are
  removed unless an administrator tagged, assigned or aliased them or a monitoring target
  registered them. Limits: 50,000 entities, 200,000 relations, 200 databases per application;
  what is dropped is counted in `argos_entity_dropped_total{reason}`.
- Entity API: `GET /api/v1/entities` (kind, name or address search, `tag=key:value` filters,
  `team`, `app_id`, `instance_id`, pages of up to 200), `GET /api/v1/entities/{id}` and
  `GET /api/v1/entities/{id}/relations`. Ids are unsigned decimal strings. Computed tags (env,
  team, service, instance, host, version, db_vendor, db_instance) always show the current
  applications, instances and team assignments. A user with selected application access sees
  the entities of its applications, the hosts they run on and the databases they use or that one
  of its teams is assigned to; everything else answers 404 like an unknown entity.
- Entity administration (audited): operator tags of an entity (`ENTITY_TAGS_CHANGED`), aliases of a
  database, for example a second host name or an AWS Aurora/RDS cluster or reader endpoint, under
  which agent targets count as that database (`ENTITY_ALIAS_ADDED`, `ENTITY_ALIAS_REMOVED`; a
  database already discovered under the alias is merged), and the databases of a team
  (`TEAM_ENTITIES_CHANGED`). Database clusters and their members (`member_of`) appear in the
  entity API and the Related panel.
- UI: a "Related" panel on the application dashboard and the instance screen lists the databases
  the application uses (with monitoring state, cluster membership and other addresses, each
  opening the Databases area) and the hosts it runs on; the team administration has a
  "Databases" tab to assign databases to a team.
- Area navigation (ADR-0011 C-293, C-295 (5)): the side menu is grouped by area: Overview, APM
  (the application screens and reports), Databases, Logs, Alerts, Dashboards (your dashboards and
  the metric explorer) and Administration (with Database monitoring for administrators).
  One-screen areas show their item without a heading, the area of the current screen stays open,
  and the menu answers the arrow keys, Home and End. The top bar's entity selector follows the
  area: the application in APM and on every application route, a database instance in
  Databases, none elsewhere; environment, team and time stay global. Application screens opened
  from a route without an application open the most recently used one. Existing addresses do
  not change.
- Databases area: `/databases` lists the database servers the applications connect to and the
  ones registered for monitoring, with vendor, address, cluster, the last connection check of
  monitored ones, the services that use each and when it was last seen; it searches on the
  server, filters by vendor and monitoring state, loads up to 1,000 rows and narrows with the
  team filter. `/databases/:entityId` summarises one database (identity, aliases, teams, cluster
  membership, tags, related services and host) and says how to enable monitoring.

- Generic metric store (ADR-0011 C-290, C-291, C-295 (2)): series keyed by entity, metric name
  and labels for the server's own producers (the integrations runner first). Points are checked
  (name, up to 16 labels, reserved tag keys refused as labels, finite values, times within the
  last 24 hours), held to cardinality caps of 2,000 active series per entity, 50,000 per metric
  name and 200,000 in all, buffered for 2 seconds and written to the new ClickHouse table
  `metric_point` with deduplication tokens; minute and hour rollups follow the existing rollup
  rules and the `argos-admin rollup rebuild` covers them. The series dictionary is in PostgreSQL
  (`metric_names`, `metric_series`). Dropped points are never silent: they are counted in
  `argos_metricstore_dropped_total{reason}` and shown next to query results and in the metric
  name list. The buffer is memory only: points not yet written when the server dies are lost.
- Metrics API (ADR-0011 C-295 (2)): `POST /api/v1/metrics/query` runs 1 to 10 queries over one
  range: a metric name, filters on entity tags (env, team, service, instance, host, db_instance,
  db_vendor, version) and labels, a time aggregation (avg, sum, min, max, last), a space
  aggregation (avg, sum, min, max, count) and up to 4 group-by keys, read from raw points or the
  1m/1h rollups like the other time series, at most 5,000 series read and 500 groups returned by
  last value. Only series of entities the caller may see are read. The agents' metrics are
  queried the same way through a read adapter (the label part of a stored name becomes series
  labels) and give the same values as the instance metrics. `GET /api/v1/metrics/names`,
  `/tag-keys` and `/tag-values` feed the pickers.
- Metric explorer (`/metrics`) and a "Metric query" widget for user-defined dashboards: up to 4
  queries with a metric picker, filter and group-by chips and aggregations, one chart with a
  legend table (last, average, minimum, maximum), the queries kept in the URL, and every state
  said on screen (a query error next to the other results, groups cut at the limit, dropped
  points, no visible series).

- Incidents (ADR-0010 C-285 (8)): a new Incidents screen (Alerts > Incidents) records each outage
  being handled as `INC-<n>` with a title, a fixed severity (SEV1 total outage, SEV2 major
  function down, SEV3 partial degradation, SEV4 minor), a status (active, stable = mitigated while
  the cause is investigated, resolved; reopen within 7 days), one commander, up to 20 linked
  applications, an impact text with an optional customer impact window, and a summary, root cause
  and postmortem in plain text. Operators declare an incident from the list, from an alert history
  row or from an active alert (title from the rule, critical as SEV2, warning as SEV3, the alert's
  application, the alert linked), and the alert rule option "declare incident on critical" does it
  automatically, attaching to the newest open incident of the application instead of opening a
  second one. While an incident is open, new firing alerts of its applications are linked
  automatically (and can be unlinked). The detail page merges notes (back-dated up to 24 hours
  before the start) and the incident's own changes with the linked alerts' transitions, the
  applications' events (deploys, configuration, kill switch, crashes, state, starts and stops,
  maintenance), the commands sent to their instances (type, user and status only) and the evidence
  captured at a critical firing, with a type filter; a "What changed" tab lists only concrete
  changes of the hour before the start (deploys, configuration changes, kill switches, agent
  restarts, instances going DOWN, emergency retention, disk alerts), nearest first, never symptoms.
  "Fill draft" writes a postmortem draft from the fields, a timeline summary, the linked alerts and
  the changes; the postmortem downloads as Markdown. The list header counts incidents per severity
  over 30 and 90 days with the mean time to resolve and follows the team filter; the top bar shows
  the open incidents you may see. Declarations, severity changes and status changes are sent to the
  channels picked at the declaration and to the notification settings of the teams owning the
  applications (incident fields only, never collected data; webhook `alert.kind` = `incident`).
  An incident is visible to users who may see one of its applications; one without an application
  only to users who see every application. Viewers read, operators declare, change and write
  notes, administrators delete. New APIs `/api/v1/incidents*`, new audit events
  `INCIDENT_DECLARED`, `INCIDENT_UPDATED` and `INCIDENT_DELETED`, PostgreSQL migration V026
  (`incidents`, `incident_apps`, `incident_channels`, `incident_alerts`, `incident_timeline`). At
  most 100 open incidents, 500 linked alerts and 1,000 notes per incident.
- Outage preparedness for alerts (ADR-0010 C-285 (2) to (7)). Maintenance windows (Alerts >
  Maintenance): operators plan one-off windows (up to 30 days) or weekly windows (days, start time
  in the server's time zone, 5 minutes to 24 hours, optional end date) for every application,
  some applications, application groups or the services of teams, optionally narrowed to
  environments, instances and rules. During a window alerts are still evaluated and recorded; only
  their notifications (firing, renotification, escalation) are held, and at the end each alert
  still firing and not acknowledged gets one "still firing after maintenance" notice. A recovery
  inside a window is sent only when its firing was notified. Windows can be edited, ended now or
  deleted; the screen lists active, upcoming, weekly and recent windows; window starts and ends are
  application events (type `maintenance`) and show as bands on dashboard and instance charts. A
  quick mute from an alert row is now a maintenance window too. Escalation: notification policies
  take up to 3 escalation steps and team notification settings up to 2 (after N minutes of FIRING
  without acknowledgement, notify more channels, teams or users; warning alerts only when the step
  says so); acknowledgement, recovery and maintenance stop escalation, taking the acknowledgement
  back or its expiry restarts it. Rules and policies take a renotification limit, renotifications
  read "repeat #n", and every notification carries an acknowledgement link
  (`/alerts?alert=<id>&action=ack`, template variable `ack_link`) that opens the acknowledgement
  dialog. Acknowledgements can expire (1, 4, 8 or 24 hours; the alert then fires again with an
  "ACK expired" notice) and be taken back; the active alert list adds a "firing longer than"
  filter (15 minutes, 1 hour, 24 hours) and bulk acknowledge and bulk mute of up to 100 selected
  alerts with a result per alert. A new health tab on the alert history (with a count badge on the
  Alerts menu) lists setup problems with a fix link: rules that reach nobody or have no data,
  alerts firing over 24 hours without acknowledgement, failing, never successful or unused
  channels, teams that reach nobody, e-mail targets without an SMTP server, maintenance windows
  longer than 7 days, applications without rules, empty escalation steps. Rule option "capture on
  critical" (thread dump, or thread dump and heap histogram) asks the instance of an instance rule,
  or the 3 busiest live instances of an application rule, once per firing through the regular
  command path as the `system` user (at most 20 such commands per 10 minutes server-wide), records
  what was captured or why not, and links the dumps from the alert's evidence dialog; rule option
  "declare incident" (off, on critical) feeds the incidents feature. New alert metric
  `active_longest_ms` (the longest running request in the active snapshots) and the recommended
  template "Stuck request" (warning 30 s, critical 60 s for 1 minute, thread dump on critical); 16
  templates now. New APIs `/api/v1/alerts/maintenance*`, `POST /api/v1/alerts/events/{id}/unack`,
  `POST /api/v1/alerts/events/bulk-ack|bulk-mute`, `GET /api/v1/alerts/events/{id}/captures`,
  `GET /api/v1/alerts/health`; `expires_in_hours` on acknowledgement; `escalation` and
  `renotify_max` on policies and team notification settings; `renotify_max`, `on_fire_capture` and
  `declare_incident` on rules; `ack_expires_at` and `held_by_maintenance` on active alerts;
  webhook `items[].notice`, `items[].repeat`, `alert.escalation_step` and `ack_link`. New audit
  events `RULE_UNACKED`, `MAINTENANCE_CREATED`, `MAINTENANCE_CHANGED` and `MAINTENANCE_DELETED`.
  PostgreSQL migration V025 (`maintenance_windows`, `alert_event_captures`, preparedness columns
  of alert states, events and deliveries).
- Service level objectives and error budgets (ADR-0010 C-285 (9)): a new SLOs screen (Alerts >
  SLOs) lists every SLO you may see with its status (healthy, at risk, budget spent, no data), SLI,
  target, error budget left and one-hour burn rate, filtered by application, status and the team
  filter. Operators define an SLO for the HTTP requests of an application or one of its services:
  availability (requests without errors, as the error rate counts them) or latency (requests at or
  under the Apdex T in force when each request arrived, or 4 × T), a target from 90% to 99.99% and
  a rolling window of 7, 28 or 30 days, with an optional owner team. The detail page charts the SLI
  per hour against the target and the error budget burn-down over the window with deploy markers,
  lists the burn rates of 5 minutes to 24 hours and the alert rules that watch the SLO, and
  creates the two recommended burn-rate alert rules in one step (fast: above 14.4 over 1 hour and
  5 minutes, critical; slow: above 6 over 6 hours and 30 minutes, warning). The server computes
  every SLO once a minute from the minute and hour rollups; a window without requests is "no data",
  never 100%. The application dashboard shows one line with its SLOs by status. New alert metrics
  `slo_burn_rate` (unit `factor`) and `slo_budget_remaining` with the rule target type `slo`;
  thresholds above the highest possible burn rate, 1 / (1 - target), are refused. New APIs
  `/api/v1/slos*`, new audit events `SLO_CREATED`, `SLO_CHANGED` and `SLO_DELETED`, PostgreSQL
  migration V027 (`slos`). At most 500 SLOs, 50 per application.
- Teams (ADR-0010 C-284 (1) to (4)): administrators group users into teams under Administration >
  Teams (at most 200 teams; a user can be in 20 teams, a team holds 500 members) and assign each
  team its services, applications or application groups like the grants of a user with selected
  access. A user with selected access now sees its own grants plus the services of its teams;
  changing members or services, or deleting a team, ends the sessions of exactly the members whose
  applications change. The Users screen shows each user's teams and an optional e-mail address
  (both editable there), and every user can change their own address on the account page after
  confirming the current password. A team filter in the top bar ("All teams", "My teams" or one
  team, remembered per browser; members start on "My teams") narrows the application selector, the
  overview, the alert history of every application and the report list (`team=<id>|mine` on those
  APIs, never wider than what the user may see). A custom dashboard can be shared with up to 10
  teams. New APIs: `/api/v1/admin/teams*`, `GET /api/v1/teams`, `GET|PUT /api/v1/account/email`;
  `email` and `team_ids` in the user administration API; dashboard visibility `team` with
  `team_ids`. New audit events `TEAM_CREATED`, `TEAM_UPDATED`, `TEAM_DELETED`,
  `TEAM_MEMBERS_CHANGED`, `TEAM_APPS_CHANGED` and `USER_EMAIL_CHANGED` (the address itself is never
  recorded). PostgreSQL migration V023.
- Team and personal alert notifications (ADR-0010 C-284 (5) to (7)): each team has notification
  settings (Administration > Teams > Notifications: up to 10 alert channels, an e-mail to every
  member with an address, the lowest severity, resolved notices), and the alerts of a team's
  services reach it automatically. Notification policies can name up to 10 teams and 20 people next
  to channels, and the routing preview lists the teams and people an alert reaches. Every user can
  choose under "My notifications" on the account page which alerts they receive by e-mail
  (applications, application groups or their teams' services, each with a lowest severity), only
  for applications they can see. The final targets are the rule's channels, the policy targets, the
  owning teams and the subscriptions, each channel and each address once; at every send a person
  who can no longer see the application, is disabled or deleted, left the team or has no address
  gets nothing, and an address gets at most 60 alert mails an hour (then one "Channel failure"
  server alert). Personal mails use the server's SMTP settings (`argos.alert.smtp.*`); without an
  SMTP server the screens say so and nothing is sent. The delivery history names each target
  (channel, team or person) and never stores an address. A channel a team uses, and a team or user
  a policy names, cannot be deleted (409). New APIs: `GET|PUT
  /api/v1/admin/teams/{teamId}/notifications`, `GET|PUT /api/v1/account/notifications`, `GET
  /api/v1/alerts/routing/recipients`; `teams` and `users` in notification policies, team and
  person targets in the routing preview, `target_kind`, `target_id` and `recipient_user_id`
  in alert deliveries. New audit events `TEAM_NOTIFICATION_CHANGED` and `USER_SUBSCRIPTIONS_CHANGED`, new
  server metric `argos_alert_user_notifications_skipped_total{reason}`. PostgreSQL migration V024.
- GC events and JVM crash logs (ADR-0010 C-282 (1), (2)): the agent now sends one event per
  garbage collection with the metric batch (start, duration, collector with its `gc` and `gc_type`
  labels, pause or cycle, major, cause, heap used before and after, the four fullest heap pools),
  read from the JVM's GC notifications off the application threads, at most 120 an instance and
  minute (major collections and pauses of 1 s or more first; the rest is counted in the new agent
  metric `argos_agent_gc_events_dropped_total`). The instance screen marks major collections and
  pauses of 1 s or more on its GC charts and lists the events under them (cause, pause, bytes
  reclaimed, long pauses highlighted). 60 seconds after it starts, the agent also looks for
  `hs_err_pid*.log` files of earlier processes (in the `-XX:ErrorFile` directory, the working
  directory and `java.io.tmpdir`, modified in the last 7 days, at most 5) and reports each once with
  only its summary header, crashing thread and stack, VM arguments (secrets masked like the
  environment dump), heap summary and system summary; registers, memory, environment variables and
  libraries never leave the JVM, and the files are never changed. The server keeps one report per
  file for 90 days with its body encrypted, adds a `crash` event at the crash time, shows the reports
  in the instance screen's new Crashes tab (viewers see the list, operators the body, audited
  `SENSITIVE_VIEW`), and offers the alert template "JVM crash" (metric `jvm_crashes`; never created
  as a recommended rule). New protocol fields `MetricBatch.gc_events` and the session message
  `CrashReport`; new ClickHouse table `gc_events` (V005, retention of the raw metrics) and
  PostgreSQL table `crash_reports` (V021); new API `GET /instances/{instanceId}/gc-events`,
  `GET /instances/{instanceId}/crashes`, `GET /instances/{instanceId}/crashes/{crashId}`; event type
  `crash`; new agent keys `metrics.gc-events.enabled` and `diagnostics.crash-log.enabled` (both on,
  both in the default `remote-config.allow`) and `diagnostics.crash-log.paths` (local only).
- Heap dumps (ADR-0010 C-282 (3), SEC-94): administrators can take a heap dump of an instance from
  its Commands tab (the new command `heap_dump`, 30 minutes of cooldown per instance, a warning that
  the application pauses and that the file holds every value in memory). The agent writes it only
  when its **local** configuration says `diagnostics.heap-dump.enabled: true` (off by default; the
  `diagnostics.heap-dump.*` keys can never be changed remotely), on HotSpot JVMs with free disk of
  1.5 times the used heap, then deletes the file after uploading it gzip-compressed over the new
  `UploadArtifact` call at no more than `diagnostics.heap-dump.max-rate` (8 MiB/s); a dump above
  `diagnostics.heap-dump.max-bytes` (2 GiB compressed) stays on the application server and its path
  is shown. The server stores heap dumps encrypted (AES-256-GCM with a key per dump wrapped by the
  master key; `argos-admin secrets rekey` re-wraps it) under `argos.artifacts.dir`, at most
  `argos.artifacts.max-total-bytes` (10 GiB) for `argos.retention.heap-dumps-days` (7 days), and
  administrators download them as `.hprof.gz` for Eclipse MAT or VisualVM. New API
  `GET /instances/{instanceId}/heap-dumps`, `GET|DELETE /heap-dumps/{commandId}`,
  `GET /heap-dumps/{commandId}/download`; new audit events `HEAP_DUMP_REQUESTED`,
  `HEAP_DUMP_DOWNLOADED`, `HEAP_DUMP_DELETED`; new PostgreSQL table `heap_dumps` (V022); new agent
  keys `diagnostics.heap-dump.enabled`, `.dir`, `.max-bytes`, `.max-rate`, `.keep-local`; new server
  keys `argos.artifacts.dir`, `argos.artifacts.max-total-bytes`, `argos.retention.heap-dumps-days`
  (`ARGOS_RETENTION_HEAP_DUMPS_DAYS`).
- gRPC instrumentation (ADR-0010 C-281 (3)): the new agent module `grpc` (grpc-java 1.36 to 1.85,
  on by default, `instrumentation.disabled: [grpc]` turns it off, also remotely) records every
  client call as an external call of `grpc://<authority>` with the full method name as operation
  (blocking, future and async stubs; a streaming call is one call with its message counts),
  propagates `traceparent`/`tracestate` in the call's metadata like the HTTP clients, and fails
  calls with a non-OK status (`DEADLINE_EXCEEDED` a timeout, `UNAVAILABLE` of a refused connection
  a connect failure). Every server call is an HTTP transaction `GRPC /<package>.<Service>/<Method>`
  (method `GRPC`) that joins the caller's trace, with the HTTP status of the gRPC code (for example
  `NOT_FOUND` 404, `UNAVAILABLE` 503, `DEADLINE_EXCEEDED` 504); only a status of 500 or more is an
  error, with the error class `grpc.<CODE>`. XLog, statistics, alerts and the application map show these transactions like
  HTTP requests; the transaction and trace screens label gRPC calls "gRPC". Messages and metadata values are never read; the agent's own connection to the
  collector is never recorded.
- MongoDB and RabbitMQ instrumentation (ADR-0010 C-281 (1), (2)): every command of the MongoDB
  Java sync driver 4.0 to 5.8 (also under Spring Data MongoDB) is an external call of
  `mongodb://host:port` with the operation `<command> <collection>` (filters, documents and values
  are never read; a timed-out wait for a server is a failed call); `RabbitTemplate` sends (Spring AMQP
  2.4 to 4.1) are external calls of `amqp://host:port` with the operation `<exchange>/<routing key>`
  and carry `traceparent` in the message headers, and every `@RabbitListener`, `MessageListener` and
  `ChannelAwareMessageListener` invocation is a `MESSAGE` transaction `rabbitmq:<queue>` in the
  sender's trace (a batch listener: one per batch). New agent modules `mongodb` and `rabbitmq` (on
  by default, `instrumentation.disabled` turns them off); the transaction view and the trace label
  these calls MongoDB and RabbitMQ.
- Log collection and search (ADR-0010 C-280): with `logs.enabled: true` (off by default, can be
  turned on remotely) the agent sends application log lines from Logback, Log4j 2 and Log4j 1.2 /
  reload4j at `logs.level` (`WARN` by default, `INFO` allowed) with the ids of the transaction that
  logged them; `logs.capture-stdout: true` also collects what the application writes to
  `System.out` (INFO) and `System.err` (WARN), stack traces joined into one line, without
  collecting a logging framework's console output twice (with the default `false` nothing is
  installed for it at start; turning it on remotely retransforms `java.io.PrintStream` once). Every line is masked by the agent before
  it is sent and again by the server (email, Korean phone and resident registration numbers, card
  numbers, bearer tokens, JWTs, agent tokens, secret `key=value` and JSON values plus
  `logs.mask-keys`, IPv4 addresses by `capture.remote-ip`); no regular expressions of your own.
  Lines beyond `logs.max-per-second` (200, burst 1,000) or a full queue are dropped and counted in
  `argos_agent_dropped_total{queue="log"}`. The new **Logs** menu group opens the Logs screen
  (levels, instance, logger prefix, search by whole words or anywhere, level bars over time, line
  details with links to the transaction and the trace, CSV, 10-second refresh), and the transaction
  and trace screens get a Logs tab. New alert metric `log_errors` (ERROR lines per minute). Log
  lines are kept `argos.retention.logs` (7 days, 1 to 90, `ARGOS_RETENTION_LOGS_DAYS`, also on the
  Administration > Privacy retention panel); the privacy deletion of a user id or an address also
  deletes matching log lines. New agent keys `logs.enabled`, `logs.level`, `logs.exclude-loggers`,
  `logs.max-per-second`, `logs.mask-keys`, `logs.mdc-keys` and `logs.capture-stdout` (all but
  `logs.mdc-keys` in the default `remote-config.allow`), new agent module `console`, new server keys
  `argos.logs.*` (per-instance and per-application line quotas, queue and writer), new server
  metrics `argos_logs_*`, new protocol RPC `SendLogs` with `AgentHello.log_batches`, new ClickHouse
  table `logs` (schema V004), new API `/api/v1/apps/{appId}/logs/*` and
  `/api/v1/traces/{traceId}/logs`.
- Redis, Kafka, JMS and Micrometer in the agent (ADR-0010 C-279 A): Redis commands through Lettuce
  (Spring Data Redis' default) and Jedis, and Kafka sends, are outgoing calls of
  `redis://host:port` and `kafka://<first bootstrap server>`, so they appear on the external calls
  screen, the application map and in external-host alerts; the operation is the command name or
  the topic, and Redis keys and values are not collected (`redis.capture-key: true` adds the first
  key name, never a value). Kafka sends carry `traceparent` and `tracestate` record headers by the
  HTTP client rules. Every Spring Kafka `@KafkaListener` invocation (a batch listener: one per
  batch) and every JMS `MessageListener` and `@JmsListener` invocation (javax and jakarta) is a
  transaction of kind `MESSAGE` named `kafka:<topic>` or `jms:<destination>` that adopts the
  incoming `traceparent`, so producer and consumer form one trace; choose "Message" in the kind
  selector to see them. Step badges read "Redis" and "Kafka" for these calls (transaction
  timeline, tree, external calls table, step panel and the trace). The application's Micrometer meters are sent as `app_` metric series
  (counters, gauges, timers, distribution summaries; tags as labels, values cut at 64 characters,
  tags whose key names personal data dropped; the families the agent already measures are
  skipped: JVM, process, system, Tomcat, pool, HTTP server, the Kafka, Redis, RabbitMQ and MongoDB
  client meters, executor meters and the Logback and Log4j 2 event counters), at most
  `metrics.micrometer.max-series` (200) series;
  `metrics.micrometer.enabled` (default true, remote) turns them off. New agent modules
  `redis-lettuce`, `redis-jedis`, `kafka`, `jms` and `micrometer`; new agent keys
  `redis.capture-key`, `metrics.micrometer.enabled` (in the default `remote-config.allow`) and
  `metrics.micrometer.max-series`.
- Diagnostic commands on the instance page's Commands tab: Heap histogram (the 100 classes with
  the most heap bytes, after the full garbage collection the JVM runs first; administrators, a
  warning before it runs, 10 minutes of cooldown per instance shown on the button), Run GC (heap
  before and after; administrators, 10-minute cooldown) and Loaded classes (the loaded class count
  and the names under an optional package prefix, at most 5,000, with a name filter; operators).
  Results are stored encrypted and kept 30 days like the other commands; a JVM that cannot run a
  command (no HotSpot DiagnosticCommand, explicit GC disabled) answers with the new reason
  `unsupported`. API: the command types `heap_histogram`, `gc_run` and `loaded_classes` (argument
  `prefix`), `GET /api/v1/instances/{instanceId}/commands/cooldowns`; protocol: `CommandType` 10 to 12 (6 to 9 stay reserved).
- Dynamic method profiling: an administrator profiles up to 50 method patterns
  (`<class glob>#<method glob>`) of one instance for 1 to 30 minutes (default 10) from the new
  Profiling tab of the instance page, sees the remaining time, can stop early and reads a
  per-method summary of the session (calls, total, average and largest time, transactions, a link
  to the transaction with the slowest call). The agent applies the session like custom methods
  (same forbidden prefixes and retransform limits) without changing its configuration, and removes
  it by itself when the time is up, also while the collector is unreachable. The agent accepts it
  only when its local `remote-config.allow` names `instrumentation.profiling.*`. Agent keys
  `instrumentation.profiling.methods` and `instrumentation.profiling.ttl-seconds`; agent event
  `PROFILING_ENDED`; API `/api/v1/instances/{instanceId}/profiling-sessions` and
  `/api/v1/profiling-sessions/{sessionId}` (`/stop`, `/summary`); PostgreSQL migration V020.
  Starts, stops and ends are audited as `CUSTOM_METHOD_CHANGED`.
- Interval maxima: the agent reports the largest number of HTTP requests in progress
  (`argos_http_inflight_max`) and of connections in use per pool (`jdbc_pool_active_max{pool}`)
  within each 5-second metrics interval, so bursts between two samples are visible; the instance
  page draws them as an "interval max" line on the Tomcat threads and connection pool panels.

- Per-application user permissions: next to its one role, every user has an application scope,
  "All applications" (the default; existing users keep it) or "Selected" applications and
  application groups (a group also covers applications put into it later). Administrators always
  see all applications. An application outside the scope answers 404 everywhere, exactly like one
  that does not exist; the application list and selector, the overview and its totals, the alert
  history and statistics, search (with its counts), the maps and the report list show only the
  user's applications, and WebSocket subscriptions and pushes follow the same scope. A trace that
  crosses into an application the user may not see keeps that application's spans for timing,
  shown as "Restricted application" without names; the maps draw such applications as one
  "Restricted" node; a custom dashboard widget of such an application says "No access".
  Notification routing, server self rules and alerts, and reports of all applications need the
  all-applications scope. Administration > Users gains an "Access" column and an "Application
  access" editor; the account menu shows the user's own scope; a user with nothing assigned sees
  "No application is assigned to you yet. Ask an administrator." A scope change ends the user's
  sessions like a role change and is audited as `APP_ACCESS_CHANGED`. API: `app_access` on
  `/api/v1/admin/users` and `/api/v1/auth/me`, `restricted` on trace nodes and the map node type
  `restricted`.
- Alert label routing and inhibition: rules carry up to 10 labels of their own (for example
  `team=payments`) next to the built-in `app`, `env`, `app_group`, `severity`, `rule`, `metric`,
  `target_type`, `instance`, `service` and `host`. Notification policies (at most 100, evaluated in
  order, conditions `=`, `!=`, `in` and `glob`, no regular expressions) add channels to the rule's
  own, stop at the first match unless they continue, and may set their own grouping and renotify
  interval. Inhibition rules (at most 50) hold the notifications of matching alerts while a source
  alert with the same labels is firing or acknowledged; the state and history are kept (the
  history shows "Held by") and a target still firing is notified once after the source resolves.
  New screen Alerts > Notification routing (viewers read, operators edit) with a one-click
  recommended rule (instance down holds the other alerts of the instance); the rule editor edits
  labels and previews where its notifications go. API `/api/v1/alerts/routing/*`; webhook bodies
  add `alert.labels` and `items[].labels` (schema version 1); message templates may use
  `{{labels.<key>}}`; alert events add `inhibited_by` and deliveries `policy_id`.
- Reports (F-S12): daily (yesterday in `argos.server.timezone`) and weekly (last Monday to
  Sunday) reports of one application or of all applications, with requests, error rate, p95,
  Apdex and collection outages compared with the previous period, an hourly or daily trend, the
  top services, SQL, error groups (new and regressed) and outgoing call hosts, alerts and deploys.
  Make one now from Reports in the analysis menu, or schedule it (at most 50 schedules) to alert
  channels: e-mail (HTML and text), Slack (summary and link) or a signed webhook. Each report is
  stored as sent and kept for `argos.retention.reports` (365 days, nightly clean-up
  `argos.ops.report-cleanup.cron`); "Save as PDF" prints the page on A4. API `/api/v1/reports`.
- Web UI themes: light, dark and follow the system, chosen in the account menu and on the account
  page (remembered per browser). Charts, the XLog canvas and Ant Design follow the theme; both
  themes pass the same contrast checks.
- Web UI key figures and summaries: the overview opens with a problem banner and five key figures;
  Services, SQL, External calls, Errors and SQL detail open with key-figure tiles and a one-line
  summary; Compare opens with "What changed" (largest regressions and improvements); the
  administration screens show a summary strip; every screen has a one-line description.
- Errors list as an issue list: new and regressed badges, relative first and last seen, affected
  services and the issue status as a chip with its actions.
- Active transactions explain themselves: an empty list says that nothing running is normal and
  proves collection works (latest snapshot age, reporting instances); the per-instance bars are
  always drawn, including idle and disconnected instances.
- Application map (F-U11): `/apps/{id}/map` (one application, one or two hops) and `/map` (every
  application of an environment) with applications, databases and external hosts, calls per minute,
  p95 and error rate on the edges, a detail panel and draggable nodes. API
  `GET /api/v1/apps/{appId}/map` and `GET /api/v1/map`; application-to-application edges come from
  distributed traces (last hour of the range) and from outgoing calls to hosts that resolve to an
  instrumented application.
- Transaction explorer `/apps/{id}/explore`: condition chips (service, response time, status,
  HTTP status, instance, error class, kind), a facet panel with counts, a summary (count, p50, p95,
  errors, average time composition), a list with a per-row time composition bar, grouping by
  instance or error, CSV, and saved views. XLog selections and the service detail's "explore slow
  requests" open it with their conditions; transaction details opened from it step through its
  order. When the list does not determine p50 and p95, they come from the XLog summary, whose
  response (`POST /api/v1/apps/{appId}/xlog/summary`) now has `p50_ms`, `p95_ms` (nearest rank)
  and `percentiles_estimated` (t-digest above two million matches).
- Period comparison `/apps/{id}/compare` (F-U12): the range against the same time yesterday, last
  week, the hour before the last deploy or a custom range, with key numbers and their changes,
  overlaid charts, services sorted by p95 change, SQL and external host changes, and new and gone
  error groups.
- Two thread dumps compared: per-state counts, threads that kept an identical stack (possibly
  stuck), new and gone threads, state and lock holder/waiter changes.
- Error issue status: open, resolved (optionally in a version) or ignored per error group, with a
  note and history; a resolved group that occurs again shows as regressed and open. API
  `PUT /api/v1/apps/{appId}/errors/groups/{groupId}/status` (operator or admin) and `status`,
  `regressed` in the error group responses (PostgreSQL tables `error_issue_status`,
  `error_issue_history`, migration V016).
- User-defined dashboards (F-U15): `/dashboards` and `/dashboards/{id}` with a 12-column grid,
  drag-and-resize editing (also by keyboard), variables (applications, environment, instance),
  eight widget types (time series, number, top list, table, XLog, active bars, alert status, note),
  three templates, private or shared visibility and duplication. Widget data is chosen from the
  metrics Argos collects (no query language). API `/api/v1/dashboards` (PostgreSQL table
  `dashboards`, migration V015).
- Repository skeleton: Gradle (Kotlin DSL) monorepo with convention plugins, JDK toolchains
  (agent modules target Java 8, server Java 21), dependency verification, and the React + TypeScript UI
  workspace built with pnpm.
- Quality gates: Spotless with SPDX headers, Error Prone, ArchUnit rules for agent advice code,
  ESLint and strict TypeScript, license allow-list checks, and agent jar shading checks.
- Open-source project files: Apache-2.0 `LICENSE`, `NOTICE`, README (English and Korean),
  contributing guide with DCO sign-off, code of conduct, security policy, governance, roadmap,
  release checklist, issue and pull request templates, and architecture decision records.
- Continuous integration on GitHub-hosted runners: pull request checks (build, lint, license,
  agent packaging, integration, security, OpenAPI compatibility, changelog, DCO), CodeQL, secret
  scanning with gitleaks, Dependabot updates and path-based pull request labels. All actions are
  pinned to commit SHAs.
- XLog canvas proof of concept at `/xlog-poc`: a Canvas 2D response-time scatter plot for up to
  150,000 generated points with linear and log axes, latency threshold, colour by status, instance
  or service, realtime mode (500 points/s, 5-minute window), drag selection with a summary panel and
  the slowest 1,000 selected points. Playwright end-to-end test and Chrome-tracing frame-time spec
  (`pnpm -C ui e2e`, `pnpm -C ui perf`).
- Sample applications for agent, compatibility, benchmark and security tests (`sample-apps/`,
  development only; `sample-apps/load` becomes the public `argos-demo-load` image): a shared
  endpoint catalog with environment switches (`SAMPLE_DB`, `SAMPLE_POOL`, `SAMPLE_ROUTING_DS`,
  `SAMPLE_VT`), `shop-boot2` (Spring Boot 2.7, Java 8, javax), the reference app `shop-boot3`
  (Spring Boot 3.5), `shop-boot4` (Spring Boot 4.1, Framework 7, Tomcat 11), `shop-heavy` (more than
  200 jars, 30,000 classes loaded at startup), `shop-batch` (`@Scheduled`, Quartz, Spring Batch),
  WAR apps on standalone Tomcat 9, 10.1 and 11 (`shop-war-javax`, `shop-war-jakarta` with two web
  apps), the `ext-stub` outgoing-call target, Dockerfiles, and smoke tasks that start each app
  without an agent and check its catalog (`./gradlew :sample-apps:<app>:sampleSmoke`).
- Load and seed traffic: the k6 benchmark scenario `sample-apps/load/bench.js` with
  `run-bench.sh` (k6 image pinned by digest, machine load recorded with the results), a demo load
  generator without third-party dependencies (fixed arrival rate, image definition for
  `argos-demo-load`), and `test/seed/seed-traffic.sh` for the PII and XSS seeds carrying the
  `ARGOS_SEED` sentinel.
- ClickHouse storage proof of concept: the bundled ClickHouse 26.8 LTS pinned by digest
  (`deploy/clickhouse/image.properties`), the initial schema `deploy/clickhouse/schema/V001__init.sql`
  (five raw tables, twelve rollups and their materialized views sharing `deploy/clickhouse/rollups/*.sql`),
  server and user configuration with three least-privilege accounts and no default user, and
  development-only tools in `test/storage/`: a synthetic telemetry generator (bulk and replay through
  deduplication tokens), the Q01-Q20 query runner and report, a standalone benchmark server script, and
  integration tests against a real ClickHouse. Results: `docs/poc/clickhouse-benchmark.md`.
- Java agent proof of concept: a single `argos-agent.jar` (Java 8 target, ByteBuddy 1.18.15 shaded
  under `io.argos.agent.shaded` with its `sun.misc.Unsafe` classes removed, isolated agent class
  loader, no temporary files as long as `-Dargos.log.dir` or the `logs` directory next to the agent
  directory is writable; otherwise the agent log falls back to `java.io.tmpdir/argos-agent-<pid>`)
  that attaches with `-javaagent` on JDK 8 to 25. It instruments the
  servlet API (javax and jakarta), Spring MVC service names, JDBC prepare/execute, `HttpURLConnection`
  and `ThreadPoolExecutor`, writes through the `noop` and `file` (JSONL) exporters (no collector
  transport yet), and answers `java -jar argos-agent.jar --version` and `--check` (JDK version only).
  The proof-of-concept configuration keys (`exporter`, `exporter.file.*`, `debug.transform-list`,
  `test.faults`) may change before the first release.
- Development-only agent tools: `test/agent/transport-poc` (P-3 transport comparison) and the P-2
  overhead harness (now `test/bench`). Results: `docs/poc/agent-poc.md` and
  `docs/poc/agent-overhead.md`.
- Agent test harness in `agent/agent-testing` (development only): `AppLauncher` (sample app x JDK x
  agent settings; Spring Boot jars and WAR apps in a standalone Tomcat bound to 127.0.0.1; local
  process or container with JDK images pinned by digest; JVM presets with
  `-XX:+BytecodeVerificationLocal` and `--sun-misc-unsafe-memory-access=deny` on JDK 25), an
  in-process gRPC `FakeCollector` with fault injection (latency, failures, hang, rejected
  authentication, stream close, restart, TLS modes) and no inbound size limit, an assertion DSL that
  tells missing values from zero, recorded transform baselines with diff, fail-safe, re-entrance and
  leak probes that never pass without data, agent log allow-list and Unsafe scan. The WO-02 attach
  and sample-app tests run on it.
- Agent test hooks for development builds: `argos.test.exporter` (`file:<dir>`, `noop`, `grpc`),
  the fault specs `transform-error` and `helper-nocdef` of `argos.test.faults`, and the diagnostic
  transform log `argos.debug.transform-log`. A fault spec that names no installed or enabled module,
  or a single advice point, logs one warning and injects nothing. Without these settings the agent
  behaves as before.
- Test layers: `check` always runs `test`, `archTest`, `contractTest` and `verifyAgentJar` and never
  the integration, security, matrix or performance tasks (a task-graph guard fails the build
  otherwise); unit-test layer rules (`checkUnitTestSources`); `matrixTest` is skipped with a warning
  outside the matrix runner; `benchTest`, `serverLoadTest`, `storageBench`, `soakTest` and
  `chaosTest` require `-Pbench.machine-profile=<id>` and fail before building anything without it.
  Test ID and requirement tag conventions in
  `test/README.md`, and `./gradlew traceabilityReport` (requirement to test to last result, Markdown
  and JSON).
- Overhead bench harness `test/bench` (development only, formerly `test/agent/overhead`): environment
  record that stops on unfit machines, A-B-A-B-A-B runner, CPU from `/proc` and cgroup v2, latency
  re-aggregated from raw k6 output with bootstrap confidence intervals, memory, thread and startup
  measurements, container and virtual-thread variants, the `docs/bench/<date>-<commit>.md` report
  with verdicts for N-01..N-04 and N-26..N-30 (INVALID when the off-run CPU variation exceeds 2%)
  and the regression warning against an approved report.
- Collector server skeleton (`server/`, Java 21, Spring Boot 4.1): a fixed start sequence
  (configuration, keys, PostgreSQL migration, ClickHouse migration, WAL recovery, listeners) that
  stops the start with one error line when a step fails and opens no port before the migrations
  have finished. Configuration under `argos.*` with validation, `*-file` secrets, short environment
  names such as `ARGOS_PG_URL`, a warning for unknown keys and an effective-configuration summary
  with masked secrets; the key list and the short environment names are checked contracts
  (`server/src/contractTest/resources/config-keys.txt`, `config-env-aliases.txt`). PostgreSQL
  schema V001 applied by Flyway with the schema owner and the role script
  `deploy/postgres/roles.sql` (runtime, audit-retention and backup accounts); the ClickHouse schema
  in `deploy/clickhouse` applied by the server's own
  migration runner with checksums recorded in PostgreSQL, idempotency checks and multi-step
  procedures for materialized-view replacement. Management port 8081 on 127.0.0.1 with `health`,
  `info` and `prometheus` (bearer token and address allow-list for the last two); readiness is UP
  only after the migrations and while PostgreSQL and ClickHouse answer. JSON Lines logs, request
  ids and the `X-Argos-Server-Version` header; the HTTP port refuses request headers over 16 KB,
  URLs over 8 KB (400 `limit_exceeded`) and bodies over 1 MB (a declared length over the limit gets
  400 `payload_too_large`, a longer chunked body is cut off). Layered boot jar with the UI bundled,
  and a container image built with Jib on a digest-pinned base image running as user 10001 that
  writes its log to `/logs/server` and its WAL to `/data/wal` (volumes owned by uid 10001).
- Agent configuration: `argos-agent.yml` (read by the agent's own bounded YAML subset parser),
  `-Dargos.<key>` and `ARGOS_<KEY>` with the precedence defaults < file < system property <
  environment, every key of the agent configuration reference registered with its type, default,
  bounds and remote column, one warning per unknown key or invalid value, and the effective
  configuration with the source of each value. The token comes from `server.token`,
  `server.token-file` or `ARGOS_TOKEN`, is shown only as `argos_****` and is left out of the
  configuration hash. Remote configuration changes are evaluated against a hard cap
  (`remote-config.allow`, by default `sampling.*`, `instrumentation.disabled`,
  `instrumentation.ignore-paths`, `log.level` and `enabled`; `server.*`, `remote-config.*`,
  `app.*` and `log.dir` can never change remotely). Reference: `docs/agent-config.md`, checked
  against the key registry by a test.
- Agent queues: five bounded queues (transactions, profiles, statistics, metrics, active snapshot)
  on JCTools MPSC queues (Apache-2.0, shaded, atomic variant without `sun.misc.Unsafe`) with a count
  limit, a 120-second age limit and a shared byte budget. Application threads only offer; a full
  queue drops its oldest entry once and retries once, and every drop is counted in
  `argos_agent_dropped_total{queue}`.
- Agent transaction model: sampling decided when a transaction ends, summary mode, folding of
  repeated steps (`repeat_count`), `truncated` and `total_steps`, an open-step stack per activation
  scope, forced end of a leaked context, transaction flags (virtual thread, leaked, summarized),
  thread names normalized into a dictionary capped at 1,000 names, unmeasured CPU time and
  allocation left absent instead of zero, and exception messages masked with the default set
  (email addresses, Korean mobile and resident registration numbers, card numbers with a Luhn
  check, IPv4 addresses, JWTs) followed by `capture.mask-patterns`.
- Agent self-protection and self-diagnostics: advice and transformation error thresholds that
  disable a module, `instrumentation.exclude-classes`, a retransformation limiter, agent counters,
  and a self-diagnostics snapshot (live ThreadLocal contexts, active registry, weak map, agent
  thread CPU, direct memory, premain time, module states and errors, drops, orphan steps, SQL
  outside transactions) that development builds write to the file named by the test-only key
  `argos.test.selfdiag-file`. `argos.debug.transform-timing` logs the time and the agent classes of
  each start step, and the agent tests keep a premain class budget per JDK.
- Server authentication and access control for the UI and the REST API:
  - Login with cookie sessions: a 15-minute access token signed with Ed25519 (JDK, no JOSE library;
    key in `conf/jwt.key`, created at the first start, or `ARGOS_JWT_KEY`; a previous key is
    accepted during a rotation), a session record in PostgreSQL and three cookies (`argos_at`,
    `argos_rt` on `/api/v1/auth/refresh`, `argos_csrf`).
  - Refresh rotation with reuse detection: a refresh token presented twice revokes its whole
    session family.
  - Sessions end at once on logout, password change or reset, role change, account disablement and
    administrator revocation, with an event other components can listen to. At most five sessions
    per user (the oldest is revoked). Optional long kiosk sessions for approved viewers on allowed
    networks, off by default.
  - CSRF protection: double-submit token in `X-Argos-CSRF` plus an `Origin` (or `Referer`) check
    against `argos.web.public-url`, and `Sec-Fetch-Site: cross-site` is refused.
  - Setup token bootstrap for the first administrator: one use, 30 minutes, shown in one log line
    and written to the owner-only file `conf/setup-token`. Unattended setup reads
    `ARGOS_ADMIN_PASSWORD_FILE` and requires `ARGOS_IP_MODE`; that administrator must change the
    password at the first login.
  - Password policy (12 to 128 characters, 10,000 common passwords refused, no user name or
    `argos` inside) and lockout after 10 failures for 15, then 30, then 60 minutes.
  - User administration API under `/api/v1/admin/users`: list, create, role, enabled, `pii.view`,
    kiosk approval, session revocation, password reset, unlock.
  - Role-based access control with the roles `viewer`, `operator` and `admin`: every REST handler
    declares its role with `@RequiresRole`, and a handler without one stops the server start, as
    does any other kind of HTTP handler (bean-name URL handlers, functional routes, custom handler
    mappings) apart from static resources. The run-time OpenAPI document is served to viewers at
    `/api/v1/openapi` (and `.yaml`) with `x-argos-role`, `x-argos-pii` and `x-argos-audit` on every
    operation.
  - API rate limits answered with 429 and `Retry-After`: login, setup and refresh 20 per minute per
    address; the API 50 per second with a burst of 100 per session; heavy queries 10 per minute;
    CSP reports 60 per minute. Rejections are counted in `argos_ratelimit_rejections_total{scope}`.
  - Security headers on every response and a Content-Security-Policy with a new nonce per request
    for the UI page, with the report endpoint `/api/v1/csp-report`.
  - One JSON error body for every API error (`{"error":{"code","message","details","request_id"}}`),
    and audit records of the authentication, user and setup events in PostgreSQL.
  - PostgreSQL migration V002 (session families and rotation, lockout level, user permissions,
    failure counts of unknown login names kept as SHA-256 of the name) and
    the configuration keys `argos.jwt-key`, `argos.jwt-key-file`, `argos.jwt-previous-key`,
    `argos.jwt-previous-key-file`, `argos.auth.setup-token-file`, `argos.admin-username`,
    `argos.admin-password-file`, `argos.security.cookie.secure`, `argos.security.kiosk.*`,
    `argos.ratelimit.api-burst-per-user`, `argos.ratelimit.csp-report-per-ip-per-minute` and
    `argos.web.csp.style-unsafe-inline`.
- Agent-collector protocol `argos.v1` in `proto/` (the single source; the agent and the server use
  the same generated code): the session stream and five batch RPCs, the protocol version, shared
  limits and latency bucket bounds, a committed field snapshot test and `buf` lint and breaking
  checks (`bash .github/scripts/check-proto.sh`, pinned container, also in the pull request lint
  job). The differences from the protocol design and the mapping to the ClickHouse columns are in
  `proto/README.md`.
- Agent gRPC transport (the default exporter): batches per kind with sequence numbers, at most four
  calls in flight, retries with the same sequence number, splitting at 1 MiB and gzip above 1 KiB;
  a session stream with hello, heartbeats and clock samples, dictionary pre-send and requests,
  instance updates, `AgentBye` with a one-second flush at shutdown, throttling and reconnects with
  jittered backoff (5 minutes after a token rejection). TLS uses the JDK provider with chain and
  host name verification (`server.tls.ca-file`); plaintext and `insecure-skip-verify` log a warning
  on every connect. One `argos-io` thread, Netty 4.1 and gRPC shaded into the agent jar with their
  `sun.misc.Unsafe` code paths off. Java 8 before 8u252 logs one error and turns only the transport
  off. Commands and configuration pushes are received and answered as rejected or not allowed;
  carrying them out comes later. Between reconnect attempts the agent holds no connection (one TCP
  connect and one name lookup per attempt); it never uses the application JVM's proxy settings; a
  session replaced by another JVM with the same instance name, or refused for good, stops the
  transport until restart with one log line; repeated gRPC and Netty warnings are logged once per
  minute (`argos_agent_library_log_suppressed_total`), and tokens are masked in exception text too.
- Development-only collector tools: a standalone fake collector
  (`./gradlew :agent:agent-testing:fakeCollectorJar`), protocol contract vectors for the server
  tests, and `--exporter grpc` with `--collector` and `--agent-config` in the overhead bench.
- The agent jar's `META-INF/THIRD-PARTY-NOTICES` carries the copyright line and BSD-3-Clause text
  of protobuf-java, the NOTICE files of Netty, gRPC and PerfMark and the MIT text of Netty's
  SLF4J-derived logging classes (verbatim upstream copies in `agent/agent-dist/src/notices/`). The
  new `checkThirdPartyNotices` step of `verifyAgentJar` fails when a bundled module under a license
  other than Apache-2.0 lacks its copyright line and license text, or a Netty, gRPC or PerfMark
  module lacks its NOTICE.
- Agent request boundaries (servlet, javax and jakarta): one HTTP request is one transaction. It
  starts on the REQUEST dispatch; forwards, includes, error pages and async re-dispatches join it and
  are counted in the new `dispatch_count`; an error page dispatch after the request has ended (Spring
  Boot's `/error`) is not recorded and is counted in `argos_agent_transactions_unanchored_total`.
  Ignore rules are checked in the order method, path, extension, user agent. Verified on Tomcat 9,
  10.1 and 11 (Spring Boot 2.7, 3.5, 4.1 and standalone WAR apps); Jetty and Undertow are not
  verified yet.
- Agent async and streaming requests (new module `servlet-async`): an async request ends exactly once
  at its last dispatch, `onComplete`, `onError`, after `onTimeout`, at the first response flush of
  server-sent events and streaming bodies (Tomcat 9, 10.1 and 11, matched by class name), or at
  `transaction.max-duration-ms`, which the agent's watch thread now enforces (`timed_out` and `leaked`
  flags). `101 Switching Protocols` responses are flagged `streaming`.
- Agent request data modes: query string `off`/`whitelist`/`full`, client address
  `masked`/`full`/`off` with `X-Forwarded-For` read only behind `capture.trusted-proxies`, user id
  `off`/`plain`/`hashed` (HMAC-SHA256 with the per-application salt from the collector; without a
  salt no user id is sent and `argos_agent_user_id_skipped_total{reason}` counts it), header allow
  list, and the new key `capture.request-id-header` (not set by default, value cut at 128 bytes).
  Every mode keeps its privacy default; the agent never reads request parameters, bodies or new
  sessions.
- Agent test harness: a servlet suite for the Spring Boot sample apps and the WAR apps, a servlet
  fixture web application without Spring (`/servlet-fixture`, Tomcat 9 and 10.1), and a Tomcat log
  check after a graceful shutdown of standalone Tomcat (no agent mention in a warning or in its
  stack trace; SEVERE records and ThreadLocal leak warnings beyond a run without the agent fail).
- Agent JDBC instrumentation: one SQL step per statement execution of the application whatever the
  pools, routing data sources and driver wrappers in between, with the execution time apart from
  the fetch time and rows, batch sizes, DBC steps named after the pool (their time counted as the
  transaction's connection wait; a lazy connection proxy is not one), COMMIT and ROLLBACK steps,
  and statements outside a transaction counted in `argos_agent_sql_outside_tx_total` instead of
  recorded. The database target is read once per connection (`getMetaData().getURL()`) and kept as
  `<vendor>://<host>:<port>/<db>` without account, password or parameters (Oracle thin and TNS,
  MySQL, MariaDB, PostgreSQL, SQL Server, Tibero, Altibase, CUBRID, DB2, H2). Bind parameters
  follow `capture.sql-parameters`: `masked` (default) sends nothing, `partial` the masked values of
  whitelisted `<column> = ?` positions and the type and length of the others, `full` every masked
  value; only JDK value types are rendered, never a stream, a large object or `toString()`, and
  each value is masked before it is cut at 256 characters. An Oracle or Tibero account or password
  in the URL, quoted or not, is removed too, and a URL that cannot be read safely (for example a
  `user:password@host` password holding `?` or `;` before `=`) keeps only the vendor.
- Agent SQL normalizer: literals become `?`, comments and whitespace collapse, `IN` lists and
  multi-row `VALUES` fold, with the string, comment and identifier rules of the database taken from
  its URL (MySQL and MariaDB `"..."` strings and `#` comments, SQL Server `[...]` identifiers and
  `$` money constants), assuming its default session settings; `sql.max-length`,
  `sql.backslash-escape` and `sql.keep-hints` apply. A statement that fails, is ambiguous or
  exceeds its work budget (about 1 ms for 64 KiB) is named `<unparsed>` and counted in
  `argos_agent_sql_unparsed_total`; the raw text is never sent or logged, and the statement cache
  keeps only lengths and hashes, never the text.
- Agent SQL normalizer fail-safe rules for non-default session settings: a PostgreSQL statement with a quote after an odd number of backslashes in a string is `<unparsed>`, SQL Server and CUBRID mask a `"..."` that is not shaped like an identifier, and a quote inside an unclosed `[name` is `<unparsed>`; an Oracle URL without a leading `@` whose `?` parameters could hold the `@` keeps only the vendor.
- Agent connection pool and Tomcat registries (new modules `pool` and `tomcat`): HikariCP, Tomcat
  JDBC and Commons DBCP 2 pools and Tomcat connectors register when they are created or started,
  read only through their own getters (never JMX), held weakly and bounded without pinning the
  application's class loader across a redeploy; the connector names and
  the first port reach the collector as an instance update. Sending the 5-second pool and connector
  metrics comes later.
- Sample application switches for the JDBC tests: `SAMPLE_DB` `mariadb`, `mssql` and `oracle` in
  `shop-boot3` (schema scripts per database), `SAMPLE_DRIVER_WRAPPER` (a delegating JDBC driver
  wrapper as the fifth connection level) and `SAMPLE_SECOND_POOL` (two pools, one restarted). The
  agent test harness runs the JDBC suite on H2 by default and on MySQL 8.4, MariaDB 11.4,
  PostgreSQL 16, SQL Server 2022 (`-Pagent.jdbc.containers=true`) and Oracle Database Free
  (`-Pagent.jdbc.oracle=true`) in containers pinned by digest, one at a time.
- Agent data ingestion in the collector server over gRPC (port 9100): agent sessions (hello checks,
  automatic registration of new instances, clock offset from heartbeats) and the five batch calls.
  An agent token writes only to its own application and to at most 8 environment variants
  registered automatically from it; an existing application of another environment is refused.
  Instance names longer than 128 characters are stored shortened with a hash suffix, so that two
  long names never merge.
  Every batch is written to a write-ahead log before it is acknowledged (`argos.wal.*`: group fsync,
  256 MiB segments, 10 GiB cap with a warning at 80 %, recovery at start), deduplicated by its
  sequence number, and loaded into the five ClickHouse raw tables by a batch writer (`argos.writer.*`:
  every 2 s or 50,000 rows, explicit column lists, deduplication tokens, retries with the same token,
  the write-ahead log as the spool while ClickHouse is unavailable). On the way the server corrects
  timestamps of agents whose clock runs more than 5 s ahead, masks error messages again before
  grouping them into error groups, records the application's Apdex threshold, and resolves
  dictionary entries with caps per instance and per application. A shutdown closes the sessions,
  drains running calls, flushes the writer and closes the log in that order; what was acknowledged
  and not yet loaded is loaded at the next start. Until encrypted storage exists, SQL bind values
  from agents in `full` mode (or an unknown mode) are removed before the log write and counted in
  `argos_collector_redacted_total`. A batch whose log write is not on disk within 1 s
  is answered `UNAVAILABLE` (retry after 1 s) and is still stored only once; while a log write is
  stuck for more than 1 s, new batches get the same answer at once without waiting, and at most
  64 MiB of batches wait in memory for the log (`argos_wal_queued_bytes`); readiness reports
  `ingest` DOWN when the loader stops; known instances keep connecting while PostgreSQL is down if
  their token is cached; one server holds at most 5,000 agent sessions.
- Collector limits, quotas and authentication: TLS 1.2 or 1.3 with AEAD cipher suites only
  (plaintext only with `argos.collector.allow-plaintext`), agent tokens checked by their SHA-256
  hash with a cache, addresses blocked for 10 minutes after 20 failed authentications in a minute
  (answered `RESOURCE_EXHAUSTED` with the remaining time, without a token lookup),
  batches above the size (checked while decompressing), item, string or repeat limits refused, and
  per-instance quotas for transactions, profile steps, metrics and statistics rows (new key
  `argos.collector.quota.stats-per-10s`, default 6,000) that remove items from the end of a batch,
  answer `ACK_PARTIAL_DROP`, and are given back when a batch is not written to the log. Instance and session caps per application and token; no gRPC reflection or
  health service. `argos.collector.max-message-bytes` accepts at most 63 MiB, so that every
  acknowledged batch fits one write-ahead log record that recovery can read.
- ClickHouse schema V002 (`deploy/clickhouse/schema/V002__ingest_columns.sql`, added columns only):
  `xlog.url_path`, `xlog.headers`, `profile_step.truncated` and `profile_step.total_steps`.
  PostgreSQL V003 adds the dictionary kind `pool` and `apps.registered_from_app_id`.
- Development-only server test tools: a protocol-level fake agent with the 18 §8 attacks
  (`server/src/testFixtures`, package `io.argos.server.testing.fakeagent`), end-to-end tests from a
  fake agent through the boot jar to ClickHouse (process kills, ClickHouse outage, broken
  materialized view, duplicates), and a 1,000 TPS ingest lag run (`-Pserver.load=true`).
- Query REST API under `/api/v1` (read-only; viewer role unless noted): overview, applications and
  instances, the application dashboard (percentiles, 1-day and 7-day baselines, events, collection
  counters, outages), instance comparison, service, SQL, outgoing-call and error statistics with
  their details, instance metrics, events, collection health, server health, storage health
  (operator), XLog (columnar JSON, gzip, deterministic sampling that keeps every error and slow
  point), the drag summary, transaction search, transaction detail with baseline and export, traces,
  active transactions and global search. Automatic source selection reads raw rows, 1-minute or
  1-hour rollups with the last 2 minutes and partial minutes from raw rows, and flags
  `retention_exceeded`. Every response has the `data`/`meta` envelope (request id, range, source,
  truncation); limits (range, rows, buckets, string and array sizes, timeout) answer 400 or 504
  with the standard error body; lists use tamper-checked keyset cursors. List endpoints export CSV
  (`format=csv`, formula-safe cells, at most 10,000 rows, audited, heavy rate-limit bucket).
  Collected strings are returned unescaped, with control characters replaced and length caps.
  ClickHouse is read only through the read-only account, with request values as query parameters
  and execution, row and memory limits on every statement. A transaction is found by its id within
  2 seconds of its id time, then within two days; beyond that the API answers 404 with
  `clock_skew_possible` and the transaction opens from a list or with `?ts`.
- OpenAPI specification `docs/api/openapi.yaml`, generated from the server by
  `./gradlew :server:generateOpenApi`, with the `x-argos-role`, `x-argos-audit`, `x-argos-pii`,
  `x-argos-csv`, `x-argos-limits`, `x-argos-source` and `x-argos-untrusted` extensions. Contract
  tests fail when the committed file differs from the code, lint it (role, audit, success schemas,
  operation ids, collected strings, JSON and CSV media types only, required properties on every
  response object; nullable properties are declared as such; request body schemas list only the
  fields the server requires and are never shared with responses) and run the role permission matrix
  from it; the pull request check rejects breaking changes (`oasdiff`) unless the pull request has
  the `breaking-change` label.
- Development-only query tools: `:server:loadQueryTestData` loads generator data into a running
  installation (for end-to-end UI tests), and the query API bench runs the N-07 and N-24 calls
  cold and warm on generator data (`-Pserver.apiBench=true`, profiles `ci`, `local` and the
  30-day `full`; the targets are enforced only on `full` data with
  `-Pserver.apiBench.enforce=true`).
- Web UI skeleton: the route tree of every screen (placeholders until each screen is built), the
  shell with application, environment and transaction kind selectors, global search box, alerts
  badge, account menu, side menu and kiosk mode; sign-in with return to the requested link, the
  first-run setup wizard (setup token, administrator, IP display mode, then a pointer to
  `argos-compose.sh token create` for the first agent token) and the account page with password
  change; one global time range (presets, absolute range in the browser time zone with its UTC
  offset, previous, next, zoom, now, live mode and "resume live", keyboard shortcuts with a `?`
  help); the URL as the state of every screen in the `docs/14` grammar (the `docs/15` spelling is
  still read), validated on load with defaults restored and a notice, and refused above 2 KB;
  English and Korean.
- UI client and safety rails: the TypeScript API types are generated from `docs/api/openapi.yaml`
  (`pnpm -C ui gen:api`, checked by `pnpm -C ui check:api`), with collected strings typed as
  untrusted; one API wrapper sends the session cookies and the CSRF header, refreshes the session
  once across tabs and returns to the sign-in page with the current link when it ends; the
  WebSocket client validates the `docs/14` frames, shares subscriptions, reconnects with backoff
  and stops after a session end. ESLint rules keep collected strings out of anything but text
  components, raw link targets out of `href` and tokens out of browser storage. zod runs without
  its JIT so that the server's nonce CSP reports no violation.
- Shared UI components: data table (server sort, column filters, include and exclude a cell value,
  column chooser, CSV through the server export), stat tile, status badge, time range picker, filter
  chips, kind and environment and application selectors, safe text, link and code block, empty,
  error, loading and partial result states, and a time series chart (uPlot) with event markers,
  collection outage shading, comparison baseline, click menu, cursor sync and an accessible table;
  design tokens with checked contrast and an Ant Design 6 theme.
- UI end-to-end suite against the real server: `pnpm -C ui e2e` builds a seeded stack (PostgreSQL,
  ClickHouse and the server boot jar in Docker on random local ports, generator data, users and
  agent traffic from the sample app), runs the specs for sign-in, deep links, time range, realtime
  (WebSocket stub until the server endpoint exists), i18n, layout at 1366x768, CSP, XSS seeds,
  accessibility (axe, no critical finding) and the common required elements, and removes the stack;
  `pnpm -C ui e2e:docker` runs them in the pinned Linux Playwright image, where the
  visual-regression baselines are compared; `pnpm -C ui perf:initial-load` records the initial load.
  The pull request workflow runs it in four shards (`e2e` job).
- UI keyboard and accessibility: a table cell value can be included or excluded from the keyboard
  (arrow keys pick the cell, Shift+F10 or the context menu key opens its menu); `t` then `1`-`9`
  picks a time range preset; every screen sets the page title; status changes of the realtime and
  kiosk badges are announced once instead of every second; placeholder and icon colours meet the
  contrast minimum. The session cache is dropped at sign-in and when the session ends. Live mode
  can be switched on only on screens that support it. Filter values are limited to 1,024 UTF-8
  bytes, as on the server: a longer table cell value cannot be included or excluded (the actions
  are disabled with an explanation) rather than being cut. `pnpm -C ui build` ends with a bundle
  size report against the budgets
  of `docs/15`. `e2e:docker` installs its packages with `npm ci` from a lock derived from
  `pnpm-lock.yaml` (integrity checked).
- XLog screen (`/apps/:appId/xlog`): the transactions of the time range as a scatter of response
  time over time, coloured by status, instance or top services (named in the legend), on a linear
  or log axis (seconds or minutes for batch jobs), with the application's latency threshold,
  "Showing N of M" when the server samples a window (the same points after a reload), collection
  outage shading and event markers (`alert=` emphasises its event). The realtime 5-minute window
  follows the `xlog` topic: duplicates are dropped by transaction id, pause stops only the window,
  resume and reconnect fill the gap through REST, points more than 60 s late are left out. A drag,
  or the keyboard (focus the plot, arrow keys, Enter), selects a region (`sel=` in the URL): the
  selection summary shows the count, the top 10 services (count, average, maximum, errors), the
  instance and status distributions and the server's HTTP status and error class distributions,
  and a row click filters the scatter and the list; the transaction list of the server search has
  the required columns, a column chooser, two server sorts, "top 1,000", include or exclude a cell
  value, the server CSV export, and Up/Down/Enter or a click opens the detail with the time hint
  and the way back to the list. While the search runs, the list shows its first rows from the
  chart's points when they are exactly the server's first rows. A hidden table and a polite
  announcement describe the chart for screen readers. Filter chips name the service, instance or
  error class instead of showing its key. A range over 24 hours is not requested: the screen offers
  the last 24 hours of that range or the last hour. Without a realtime message for 30 seconds the
  screen fills the window through REST every 10 seconds and says so; a drag while live keeps the
  5-minute window the chart showed.
  Filters the APIs cannot apply are listed as not applied, never emulated.
- `GET /apps/{appId}` returns `kinds`, the transaction kinds the application recorded in the last
  7 days (null when ClickHouse cannot answer); the kind filter disables Batch for an application
  without batch jobs.
- Transaction detail screen: a summary of every collected field with the request method and URL
  (CPU time and allocated memory say "not measurable" for virtual threads, missing values show a
  dash, never 0; user id and remote IP with their collection mode), the position among the same
  service's requests (p50, p95, percentile) and a side-by-side comparison with a normal request on
  a shared or own time scale, the reason a profile was not captured, and the tabs timeline
  (uninstrumented time in grey, equal to the summary value and highlighted from 20 %, stack capture
  and error marks, summary-mode rows outside the time axis, side panel), call tree with repeated
  calls folded (count and sum), SQL (normalized text, parameters as the server masked them,
  execution apart from connection wait per pool), external calls (failure kind), error, stack
  captures side by side with common frames, and headers. Previous and next follow the order of the XLog list the detail
  was opened from; links to the SQL, external and error statistics, the trace and the calling
  transaction keep the time range; JSON export through the audited server export; copy link.
- Distributed trace view: tree and timeline of the trace's transactions with application,
  environment, service, instance, version, status and time, the caller's HTTP step next to the
  callee with the network and wait time between them (both durations, without claiming a cause,
  when the caller step is shorter), external calls and missing nodes (not instrumented, not
  collected yet with "query again", profile not captured), the critical path,
  links to each transaction's detail and to the application's dashboard for the same time range,
  copy trace ID, JSON export of the loaded trace, and 7- and 30-day searches. Both screens draw
  their rows as a virtual DOM list (keyboard navigation, 24 px rows) shared in
  `ui/src/components/waterfall`.
- Application dashboard (`/apps/:appId/dashboard`): six summary tiles (TPS, average, p95, p99,
  error rate, active) with sparklines and the change against the previous range or 7 days earlier
  (`tileRef`), nine time series charts with a shared cursor (TPS, response time average/p95/p99,
  error rate, active, heap and GC pause, process CPU, Tomcat threads, connection pool usage per pool,
  external call time and errors), a comparison baseline (1 or 7 days earlier, dashed), event markers
  (`alert=` emphasises its event), collection outage shading on every chart, drag to zoom (switches
  to an absolute range) and a point menu that opens XLog around the bucket. Below the charts:
  instance tiles (state colour and label, active bar, heap, CPU, link to the instance), the
  instance comparison table (TPS, p95, error rate, active, heap, CPU, pool usage, uptime; sorting in
  the URL, the outliers the server flags highlighted, a cell value adds an instance filter, server CSV
  export), the firing alerts panel (says "not available" until the alert engine exists) and the
  collection status panel (agent and server drops, ingest lag, clock skew, excluded requests with
  reasons, late arrivals, running batch jobs; a dash when not measured, never 0). While live, the
  `counter` topic updates the tiles, the last bucket and the instance states every 5 seconds;
  reconnects and 30 seconds without a message are filled through REST.
- Docker Compose installation (`deploy/compose/`): the server, ClickHouse and PostgreSQL with no
  default credentials and only ports 8080 (UI and API) and 9100 (agent gRPC, TLS) published. The
  databases sit on an internal network without a route out, every image reference except the
  locally built server image is pinned by digest, and the server runs as uid 10001 with a read-only
  root file system. `argos-env-init.sh` checks the prerequisites, plans the container memory from
  the host memory and generates every password and key from a cryptographically secure random
  generator into `secrets/` (directory 0700, files 0600; ClickHouse receives SHA-256 hashes only),
  refusing empty, short or default secrets before anything is hashed; `.env` holds settings only.
  `argos-compose.sh` starts, stops and inspects the stack and issues agent tokens (`token create`:
  printed once, at most 5 active tokens per application, recorded in the audit log). `smoke.sh`
  checks the installed state: file modes, published ports, images, networks, the server user,
  health, Actuator and the setup token. Overlays publish the management port on 127.0.0.1:8081,
  switch to the unattended setup, or add an example nginx reverse proxy on 443. Installation
  guide: `docs/install/compose.md` (Korean: `docs/install/compose.ko.md`).
- Server container image: `/data`, `/data/tmp` and `/logs` belong to uid 10001 in the image, so new
  volumes need no preparation; `HOME=/data`; the JVM options of the deployment design with the
  heap from `JAVA_TOOL_OPTIONS`; a reproducible creation time.
- Docker Compose installation checks: `argos-compose.sh up` refuses to start when the containers
  cannot read their configuration files (a checkout under umask 027 or 077), and with the reverse
  proxy unless port 8080 is published on 127.0.0.1 only. The example proxy overwrites
  `X-Forwarded-For`, and the server trusts forwarded headers from the proxy's fixed address only.
  `argos-env-init.sh --force` refuses to replace the secrets while volumes of the installation
  exist. `token create` prints the agent configuration with the server address taken from the gRPC
  certificate. `smoke.sh` signs in only with `--check-admin-login` (unattended setup, right after
  the installation).
- Demo profile of the Docker Compose installation: `./argos-env-init.sh --demo` followed by
  `docker compose --profile demo up -d` starts Argos with two demo applications that have the agent
  attached (`order-api` and `payment-api`, one image `argos-demo-app` built from
  `sample-apps/demo-app`: Spring Boot 4.1, PostgreSQL driver, Log4j 2, allow-listed licenses only), their
  own PostgreSQL database, and a load generator (`argos-demo-load`, 50 requests per second: normal,
  slow, errors, N+1 queries, order to payment calls) plus a scheduled settlement batch every
  2 minutes, so XLog, traces, statistics, batches and alerts show data within minutes.
  `docker compose --profile demo down -v` removes everything. Demo mode (`ARGOS_DEMO_MODE=true`,
  written only by `--demo`) is the only installation with plaintext gRPC: the server supplies the
  plaintext collector defaults, logs a warning at every start, and every screen, including sign-in,
  shows the banner "DEMO MODE: plaintext gRPC enabled, sample traffic". The demo agent tokens and
  the demo database password are generated files in `secrets/` (0600), never in `.env`; the demo
  services sit on the internal network only and the ports are published on 127.0.0.1 by default.
  Images build locally with `./gradlew :server:jibDockerBuild :sample-apps:demo-app:jibDockerBuild
  :sample-apps:load:jibDockerBuild` until published images exist. On Docker Desktop (Windows, macOS,
  WSL) the demo starts without a manual permission step: the demo overlay sets
  `ARGOS_SECURITY_MASTERKEY_PERMISSIVE=true`, so the server skips the permission check of its master
  key file there (one warning per start); production files never set it.
- Server setting `argos.bootstrap.apps-file` (`ARGOS_BOOTSTRAP_APPS_FILE`): a YAML file of
  applications (`name`, `env`, `token-file`) registered at every start, idempotently, with agent
  tokens generated by the installation (the server stores the SHA-256 hash and prefix only and
  records `TOKEN_ISSUED`). Server setting `argos.demo.enabled` (`ARGOS_DEMO_MODE`), and
  `GET /api/v1/setup/status` reports `demo_mode`.
- Docker Compose operations: `argos-compose.sh backup`, `restore`, `upgrade` and `diag` (scripts
  `backup.sh`, `restore.sh` and `diag-bundle.sh`; guide `docs/ops/backup-restore.md`, recovery
  rehearsal `docs/ops/recovery-rehearsal.md`). A backup is a PostgreSQL dump and a manifest (image,
  schema version, master key id, checksums) in a set directory of mode 0700 with files of mode
  0600, optionally encrypted with age or GnuPG when the tool is already installed (never
  downloaded), kept 7 days by default; `--clickhouse` adds an incremental ClickHouse backup to an
  external mount (`ARGOS_CH_BACKUP_DIR`, refused on the disk of the ClickHouse data). A restore
  checks the checksums and the master key id first, restores into a staging database, proves the
  key by decrypting the stored secrets and only then swaps the database, so a wrong key leaves the
  installation unchanged; it then runs the migrations, warns when PostgreSQL and ClickHouse come
  from different points in time and runs a consistency check. `upgrade --image` checks the version
  order, takes a backup, replaces the server image and starts it (exit 8 asks for
  `upgrade --rollback`). `diag` writes one archive (0600) with the server's masked diagnostic bundle,
  the container states, image digests, a masked `.env` and masked database logs.
- `argos-env-init.sh --self-signed-tls HOST[,HOST...]` creates an evaluation-only self-signed gRPC
  certificate with the given names (private key 0600) and warns that it is for evaluation; it is
  never the default.
- `argos-admin secrets verify [--purpose backup|restore|manual] [--json]`: decrypts every stored
  secret with the configured master key and its previous key and reports the key ids, without
  printing a secret (exit 1 when a secret does not decrypt).
- Instance states: every instance is UP, STALE (60 seconds without a heartbeat), DOWN (180 seconds
  without one, or 5 minutes after the agent's shutdown message without a reconnect) or WARN (clock
  offset of 1 second or more, drops in the last 5 minutes, the lowest accepted agent version, a
  disabled module, the kill switch, a configuration different from the application's majority, or
  leaked contexts). Transitions are stored as state events, feed the collection outages of the
  dashboard and XLog, and are exported as `argos_instances{state}` and `argos_clock_offset_ms`. The
  REST APIs report the state and the disabled modules. A session without any message for 90 seconds
  is closed. An instance that restarts under a temporary `host:pid` name is merged back into its
  earlier instance once the agent reports its port. Instances without contact for 7 days are
  archived and deleted 30 days later.
- Approval queue: a Hello for an environment without automatic registration, or beyond the
  8-variant limit, is queued in `pending_registrations` (attempts and last attempt, at most 1,000
  rows, the oldest replaced) instead of being dropped; an approved variant is accepted on the
  agent's next retry with its existing token. PostgreSQL migration V004.
- Realtime WebSocket `/ws`: the `xlog`, `counter`, `active` and `overview` topics (with `alert` and
  `admin` accepted for later use) on an in-memory bus that never blocks ingest. A slow subscriber
  loses its oldest XLog pushes first and is told how many (`notice` backpressure, `dropped`), and
  keeps only the newest counter, active and overview push. Points arrive within a second of their
  receipt; points more than 60 seconds late are stored but not pushed. The handshake requires the
  session cookie and the server's own origin; a session that is signed out, revoked, disabled or
  changes its password is closed within a second with code 4401 after a `reauth` frame. Limits:
  5 connections per user, 20 subscriptions per connection, subscription changes rate limited,
  4 KiB per client message, 60 seconds without a client message.
- Active transactions gauge: every active snapshot is stored as `argos_active_transactions`, and
  the dashboard's active series is the sum over the instances (empty where no snapshot exists).
- Overview screen (`/overview`, the default screen after sign-in): every application of the
  environment and application group filters as a dense table or as cards (the choice is
  remembered), with its state, instances up of total, TPS, p95, error rate, active and running
  batch jobs, firing alerts, last deploy and one-hour TPS, p95 and error rate trends; a missing
  value shows a dash, never 0. Applications that are not UP or have firing alerts stay on top
  whatever the sort (state, error rate, p95, alerts, kept in the URL). A click opens the
  application's dashboard with the same time range, kind, environment and live mode. Side panels
  show the firing alerts of all applications and the collection server's own state (ingest lag,
  agent sessions; disk usage, certificate expiry and channel failures say "not available" until
  they are measured). While live, the `overview` topic updates the rows every 5 seconds without a
  REST query. Kiosk mode (`?kiosk=1`) hides the top bar and the menu. At 1366x768, 30 applications
  fit without scrolling. The application selector is disabled on screens that are not about one
  application.
- Full statistics and rollups: every SQL and outgoing call statistic the agent sends is stored
  without sampling and rolled up per minute and per hour (`sql_stat_*`, `ext_stat_*`, split by
  transaction kind); a resent batch adds nothing. The hourly instance rollup `instance_stat_1h`
  (ClickHouse migration V003, kept 365 days) serves instance-filtered dashboards over long ranges.
- Nightly consistency check (`argos.ops.reconcile.cron`, 03:00 server time): the previous UTC day's
  transaction counts are compared with the application, service and instance rollups, the minute
  rollups with their raw tables and the hourly rollups with their minute rollups; mismatching days
  are rebuilt automatically (at most twice) and checked again. The statement counts of transactions
  against the SQL and outgoing call statistics are recorded only. Results are stored in
  `reconcile_results` (PostgreSQL migration V005) and exported as
  `argos_reconcile_mismatch_minutes{app}`.
- `argos-admin` commands in the server jar (`java -jar argos-server-<version>.jar admin ...`, logs on
  stderr, exit code 0 success, 1 failure, 2 usage error): `rollup rebuild --date <day> [--table <t>]...
  [--json]` rebuilds a day's minute rollups and the month's hourly rollups byte for byte through
  staging tables and `REPLACE PARTITION`; `consistency check --date <day> [--rebuild] [--json]` runs
  the nightly check on demand; `apdex reapply --app <id> [--service <id>] --from <day> --to <day>`
  applies the current Apdex threshold retroactively to raw transactions still within retention and
  rebuilds those days. All three share one lock with the nightly job.
- Service Apdex thresholds: a per-service threshold overrides the application's (at most 1,000 per
  application, PostgreSQL migration V006). The threshold is stamped on each transaction at receipt
  and kept through a write-ahead log replay, so a change applies from then on and earlier minutes
  keep their values; every change adds an `apdex_t_change` event marker to the dashboard and the
  events API.
- Error groups keep one representative stack: the first error profile of a group is resolved
  through the frame dictionary (also when the dictionary arrives later), masked and stored once,
  and returned by the error group API.
- Application dashboard: the CPU chart shows system CPU next to process CPU, the average, p99 and
  active tiles show their change against the previous range or 7 days earlier, an instance can be
  excluded (`f.instance=!<id>`, API parameter `exclude_instance`, at most 100), and instance-filtered
  views follow the same source rule as the whole application, including the hourly rollup for long
  ranges. While live, the `counter` topic fills heap
  used, GC pause and CPU from the agents' JVM metrics (empty, never 0, when no sample arrived).
- Statistics screens (side menu STATISTICS, `/apps/:appId/stats/{services,sql,external,errors}`):
  Top N tables (10, 50, 100 or 500 rows) with sort by total time, count, average, p95 and errors,
  change against the previous range (count, p95, error rate), kind and environment filters, value
  click and column filters (kept in the URL and passed to the related transactions in XLog), and a
  server CSV export of the same question. Bucket-estimated SQL and external-call percentiles carry an
  "estimated" badge. Service detail: trend with deploy markers, per-version p95 table, instance
  distribution and a cross view of the service's SQL, external calls and error groups. SQL detail:
  calling services with their share, instances, databases, normalized and original text shown as
  text, connection wait shown as not measured. External call detail per host: timeouts and connect
  failures, trend, calling services and related transactions. Error analysis: a "new" filter,
  first and last seen, masked message pattern, representative stack, version and instance
  distribution and the last 10 transactions. Each screen loads as its own route chunk.
- Query API: `sort=p95_ms` on `GET /apps/{appId}/sql/stats` and `/external/stats` (also for the
  CSV export), ordered by the same bucket estimate as the returned `p95_ms`, and `compare_prev` on
  `GET /apps/{appId}/errors/groups` adding `delta.count` against the previous range of the same
  length (empty when the group did not occur then; CSV column `delta_count`).
- Agent HTTP client instrumentation for six clients: `HttpURLConnection` (also under
  `RestTemplate`), the JDK 11+ `java.net.http.HttpClient` (`send` and `sendAsync`), Apache
  HttpClient 4.5 and 5 (classic), OkHttp 3 and 4 (`execute` and `enqueue`) and Reactor Netty
  `HttpClient` under Spring `WebClient` (`block`, futures and `subscribe` inside a request). Each
  call inside a transaction is one external-call step named by `scheme://host:port`, with the path
  (no query), the status and a failure class: timeout, connection failure, HTTP 5xx or other (by
  cause and the same for every client: any connect or response timeout is a timeout, including
  Netty's connect timeout and OkHttp's whole-call timeout (`callTimeout`); a refused or unreachable
  host is a connection failure); a
  followed redirect is one step with the final status. Transactions count their external calls and
  external time.
- W3C trace context propagation: the agent sends `traceparent` (and `tracestate`) on outgoing calls,
  keeps a `traceparent` the application set itself, and a servlet request that arrives with a valid
  `traceparent` continues that trace (parent span, validated and bounded `tracestate` passed on).
  The `propagation.*` settings now take effect: `propagation.exclude-hosts` sends neither header to
  the listed hosts, and only hosts in `propagation.argos-state.hosts` receive the `argos` tracestate
  entry, from which the receiving agent records the caller application (`caller_app_id`) that links
  a distributed trace across applications. No `argos` entry is sent by default; without it,
  `GET /traces/{traceId}` links a callee to the transaction of the trace whose span id is the
  callee's parent span id, so distributed traces stay connected with the default settings.
- `GET /apps/{appId}/external/{hostId}` adds per-bucket `timeouts` and `connect_failures` series,
  drawn in the trend of the external call detail screen with their totals.
- Active transactions screen (`/apps/:appId/active`, side menu "Active transactions"): per-instance
  bars of running transactions in four elapsed bands (default 1, 3 and 8 seconds, adjustable per
  viewer in the browser), instance state badges (WARN, STALE, DOWN), a top summary (total, count in
  the slowest band, busiest instance) with a link to the alert rules of `active_transactions`, and a
  list of every running transaction with instance, service, elapsed time, state with its detail
  (SQL summary, called host, database of a connection wait, method, async wait), thread (virtual
  threads marked), user, client IP (shown as "Not collected" when the collection mode is off), kind
  and start time, sorted by elapsed time. The screen follows the `active` realtime topic every 5
  seconds with an "as of N s ago" age computed on the server clock, can be paused, shows "Updates
  stopped" when snapshots stop arriving and recovers by itself after a reconnect; filters for
  instance (also by clicking a bar), service, kind and state are kept in the URL. A selected row
  links to the recent completed transactions of the same service in XLog. Operators can show the
  thread stack of a running transaction (state, frames and whether the thread still runs that
  transaction) and take a thread dump that opens in the instance's dump viewer; viewers see both
  actions disabled with the reason. Instance names link to the instance detail. The screen loads
  as its own route chunk.
- Instance detail screen (`/apps/:appId/instances/:instanceId`) and instance list
  (`/apps/:appId/instances`): a header with state, application, environment, version, agent
  version (old or unsupported warning), JVM, OS, host, PID, cgroup, start time, uptime, restarts in
  the selected range, clock skew, drops, disabled modules, IP capture mode and virtual threads;
  links to the instance's XLog (coloured by instance), active transactions, alert history and
  configuration history. The metrics tab draws heap, memory pools, GC count and pause per
  collector, threads, classes, process and system CPU (with the container limit), file
  descriptors, Tomcat per connector, connection pools per pool, system memory, disk and network
  with a synchronised cursor, deployment and instance event markers and an optional baseline from
  the same range seven days earlier; series the agent does not report show "Not measured". The
  environment tab shows the effective configuration with the source of each key, the remotely
  changeable keys, module status, the public self-diagnosis summary, and for administrators the
  masked environment dump (environment, system properties, JVM arguments). The commands tab
  offers thread dump, thread stack and self diagnosis to operators and reload config and
  environment dump to administrators, with a confirmation, live status, error and expiry reasons
  and the command history (requester, time, duration, size; results open only for the requester
  and administrators). The thread dump viewer groups threads by state with counts, collapses
  identical stacks, shows lock owners and waiters and deadlocks, marks virtual threads, searches
  thread names, classes and methods, links threads to their running transaction, keeps the last
  20 dumps, warns when a dump was cut and downloads the dump as `.txt` generated in the browser.
  The screen loads as its own route chunk with its own `instance` and `commands` locales.
- Command history (`GET /api/v1/commands/{id}`, `GET /api/v1/instances/{id}/commands`) returns
  `requested_by_name`. The development-only active feeder answers remote commands with
  `--commands` for end-to-end tests.
- Alert engine: rules per application, environment and target (application, service, instance,
  external host) over latency percentiles, error rate, throughput, active transactions, JVM and
  pool metrics, batch runs, instance state and the server's own health, evaluated every 10 seconds
  from in-memory windows (up to 15 minutes) or the 1-minute rollups (longer windows). A state machine
  with pending (`for`), firing, acknowledged, resolved and no-data states, warn and critical levels,
  a recovery threshold, re-notification, a minimum sample count (low-traffic applications do not
  fire), a warm-up grace for new instances, active hours, mute schedules and time-limited mutes (at
  most 30 days). An agent that says goodbye and reconnects within 5 minutes raises no instance-down
  alert. Notifications of the same application, environment and severity are grouped: the first
  goes out at once, later ones within 30 seconds are combined (at most 20 listed). Messages use a
  fixed set of template variables and carry a deep link to the dashboard around the alert time.
- Alert REST API under `/api/v1/alerts`: rules (create, update, delete, enable, disable, clone,
  history, preview over up to 7 days), templates and template apply, events with acknowledgement,
  mutes, statistics, and notification channels with a test send and webhook signing key rotation.
  Rule, mute and channel changes are audited; viewers read, operators change rules, administrators
  manage channels.
- Notification channels: email (SMTP with STARTTLS required by default), Slack incoming webhooks
  and generic webhooks with a versioned JSON payload (`schema_version` 1) signed with HMAC-SHA256
  (`X-Argos-Signature`, two signatures during a key rotation grace of 7 days). Each delivery is tried
  up to 4 times (retries after 1, 5 and 30 seconds); a channel that fails 3 deliveries in a row is
  marked failing and raises a self alert on the other channels. Delivery records keep status and
  error codes only and are removed after the alert event retention.
- Default alert templates: 14 templates (10 application, 4 server) following the product plan. The
  recommended application rules are created when an application registers, the server rules once
  on first start, and a rule made from an older template version shows the field differences.
- The "Firing alerts" panels of the overview and the application dashboard list the engine's
  firing and acknowledged alerts (`GET /overview/alerts`, `Dashboard.firing`, per-application
  `firing {critical, warn}`, `alerts_firing_total`), and the server health panel shows the channel
  delivery failures of the last 24 hours.
- Agent metrics every 5 seconds (aligned to the wall clock) on a new agent thread `argos-metrics`:
  JVM memory by area, pool and buffer, garbage collection counts and time with a normalised
  collector name and type (G1, Parallel, Serial, CMS, Shenandoah, ZGC including generational ZGC)
  and `jvm_gc_pause_seconds_total` that counts pauses only, threads, classes, process CPU, open
  file descriptors, uptime, system CPU, memory, local disk sizes and network traffic (Linux),
  container CPU and memory limits and CPU throttling from cgroup v1 or v2 (the agent now reports
  the detected cgroup version), JDBC pool and Tomcat connector gauges, connection waits per pool,
  and the agent's own counters. Metrics are read without JMX remote access and work with Spring's
  default `spring.jmx.enabled=false`. Counters are sent with a reset-corrected delta; at most
  `metrics.max-series` (500) series are kept and further series are dropped and counted
  (`argos_agent_metric_series_dropped_total`). Metric names follow the OpenMetrics conventions and
  the list is kept as a public contract.
- Full SQL and external call statistics from the agent: every execution and every outgoing call
  is counted in 10-second windows aligned to the wall clock, independently of profile sampling,
  with counts, errors, timeouts, connection failures, execute and fetch time, fetched rows, maximum
  and latency buckets per statement, database and transaction kind or per external host. Keys
  beyond `stats.max-keys` (SQL, default 5,000) and 1,000 hosts per window go to an overflow row
  and are counted; the open window is sent once at shutdown.
- Active transaction snapshots from the agent every 5 seconds (or the server's interval): up to
  500 running transactions, longest first, with their state (in a method, running SQL, waiting for
  a connection, calling a host, async wait), the SQL text or host of the state, thread, user and
  client IP under the configured collection modes. Dictionary entries of statistics and snapshots
  are sent before the batch, so the active transactions screen shows the SQL text at once.
- Alert screens (side menu ALERTS, each a lazy route chunk): the alert history (`/alerts`) pins the
  firing and acknowledged alerts of every or the selected application with counts by severity and
  the channel status, lists the state transitions with time, application, target, rule, severity,
  transition and its reason, value and threshold with units, duration, deliveries and who
  acknowledged, filters by range, application, environment, severity, state, rule and failed
  deliveries, and offers per row the deep link, rule edit, acknowledge with a note and mute this
  target (up to 30 days), plus 7- and 30-day alert statistics. Alert rules (`/alerts/rules`): list,
  create from a default template with the changed fields marked, every rule field, message template
  variables with completion and an error for anything not allowed, a debounced 7-day preview with
  firing times, count and longest firing, clone to another application or environment, disable
  apart from delete, and the revision history. Notification channels (`/alerts/channels`): e-mail,
  Slack and webhook with the server's destination check result, the destination shown only masked
  after saving, test send, and webhook signing key rotation shown once. In live mode the `alert`
  topic refreshes the history.
- Dashboard and XLog charts draw the application's alert state transitions of the range as markers;
  a link with `alert=<event id>` emphasises that transition and shows its summary above the charts.
- Alert API: `alert_events.reason` (PostgreSQL migration V009, a closed list: condition, cleared,
  escalated, acked, resolved, target_gone, rule_disabled, rule_deleted, no_data, data_returned;
  older events have none) in the alert events; `rule.metric` and `rule.unit` (the unit of value and
  threshold) on alert events, `GET /overview/alerts` and the dashboard's firing alerts; and
  `changed_by_name` in a rule's revision history.
- Agent token API (administrators): issue (`POST /api/v1/admin/apps/{appId}/tokens`, the token is
  shown once, 365 days by default, 1 to 3650), list, rotate (the previous token stays valid for a
  7-day grace period) and revoke with a reason. At most 5 active tokens per application. Revoking
  a token ends the agent sessions that use it at once with `UNAUTHENTICATED`; a job marks expired
  tokens and ends their sessions too, and `argos_agent_token_expiry_seconds{token_prefix}` shows the
  time left. PostgreSQL migration V010 (`agent_tokens.revoked_by`, `revoke_reason`).
- `argos-admin token create --app --env [--expires-days] [--actor] [--json]` issues an agent token
  through the server's token service (creating the application when missing).
- Remote commands (`POST /api/v1/commands`, `GET /api/v1/commands/{id}`, `/result`): thread dump,
  thread stack and self diagnostics for operators, reload config and environment dump for
  administrators. A command must reach the agent within 60 seconds, one command runs per instance
  at a time, at most 10 per instance per minute, and a command ends as expired when its session
  ends or no result arrives within 120 seconds. Results (up to 1 MiB) are stored compressed and
  encrypted with the master key for 30 days, readable only by the requester and administrators,
  with thread dumps parsed into threads and deadlocks.
  PostgreSQL migration V011 (`commands` columns, `config_changes` columns, `app_config`).
- Agent configuration changes (administrators): propose a change with a required reason and see the
  diff and, per instance, the keys its `remote-config.allow` refuses; apply it to the connected
  instances (each receives only the keys it allows) with per-instance results (applied, partial,
  rejected, offline, pending), hand pending values to instances in their next hello, revert a change,
  and see configuration drift. Server-side validation follows the agent key reference (unknown,
  immutable, out-of-range values and masking reductions are refused). The kill switch turns an
  application's agents off or on with a reason. Operators see an instance's effective configuration
  (`GET /api/v1/instances/{id}/effective-config`).
- Application management: create (`POST /api/v1/apps`), update group, Apdex T, registration policy
  and `app_packages` (`PATCH`), delete with name confirmation (tokens revoked, sessions closed,
  alert rules removed), archive and delete instances, per-service Apdex overrides
  (`PUT`/`DELETE /api/v1/apps/{appId}/services/{serviceId}/apdex`), and the pending registration
  queue (`/api/v1/admin/pending-registrations`, approve or reject). `GET /apps/{appId}` returns
  `app_packages`, and the transaction and error screens show the application's own stack frames in
  bold. PostgreSQL migration V012 (`apps.app_packages`, soft delete of applications and users).
- Deployment and custom events: `POST /api/v1/events` with a session or with an application's agent
  token as `Authorization: Bearer` (for deployment scripts, 60 per application per minute), and
  `DELETE /api/v1/events/{eventId}` for administrators.
- Own sessions: `GET /api/v1/auth/sessions` and `DELETE /api/v1/auth/sessions/{id}`, shown on the
  account page with an end-session button; administrators can delete users
  (`DELETE /api/v1/admin/users/{id}`). The setup wizard has an optional first-application step that
  registers the application, shows its agent token once and the `-javaagent` options.
- The realtime `alert` push carries `rule` as `{id, name, metric, unit}` like the REST API.
- Async work joins its transaction: tasks handed to `ThreadPoolExecutor`,
  `ScheduledThreadPoolExecutor`, `ForkJoinPool` (including parallel streams), the JDK 21+
  `ThreadPerTaskExecutor` (`Executors.newVirtualThreadPerTaskExecutor()`), Tomcat's executor and
  Spring's `ThreadPoolTaskExecutor`, `ThreadPoolTaskScheduler` and `SimpleAsyncTaskExecutor`
  (so `@Async` methods), and the eight `CompletableFuture.*Async` methods carry the request's
  transaction, so their SQL, HTTP calls and steps show in the same transaction (with
  `async.step=true` under one ASYNC step per task). Tasks are never wrapped: `remove()`,
  `cancel()` and the queue stay the application's own, executors outside the allow-list are not
  transformed, and a pooled thread that runs a task without a transaction sees none. Application
  task classes defined after the agent started carry the transaction in an added field, other
  tasks in a weak map.
- Virtual threads (JDK 21+): transactions on virtual threads (Spring Boot
  `spring.threads.virtual.enabled`, Tomcat `tomcat-handler-N`) are flagged, their thread names
  are normalized to one dictionary entry, CPU time and allocated bytes are sent as missing instead
  of a wrong value, and the agent reports virtual thread use to the server once per session.
- The agent answers remote commands: thread dump (JSON with locks and deadlocks on every JDK,
  virtual threads on JDK 21+ through `HotSpotDiagnosticMXBean.dumpThreads`, the running
  transaction of each thread, cut at 1 MiB), thread stack of a running transaction or thread, self
  diagnostics (version, effective configuration with sources, allow list, queues, agent threads),
  environment dump (environment, system properties and JVM arguments masked inside the agent by
  fixed key and value rules, including `-Dkey=value` items of `JAVA_TOOL_OPTIONS` and similar
  variables; `commands.env-dump.mask-patterns` only adds patterns and no setting turns masking off)
  and config reload (re-reads the local configuration and lists the keys that need a restart).
  Commands are a closed list run one at a time on one agent thread, with a time to live counted
  from receipt and per-type cooldowns. The self diagnostics list each instrumentation module with
  its state and, when it does not run, the reason.
- The agent applies remote configuration changes and the `ServerHello` configuration: only keys in
  its local `remote-config.allow` are applied (a hard cap; an allowed remote value wins over the
  local one), other keys are refused with a reason and keep their local value, keys the running
  agent cannot change are refused as `restart_required`, and the result carries the applied keys,
  the refused keys and the new configuration hash. The remote kill switch turns instrumentation off
  and on while the session and metrics continue. Custom method patterns that start with a forbidden
  prefix (`java.`, `io.argos.` and others) are ignored, a pattern matching more than 500 classes is
  disabled, and a change retransforms at most 50 classes once per minute.
- Batch transactions: Spring `@Scheduled` methods (Spring 5.3 to 7.0), Quartz jobs (2.3 to 2.5)
  and Spring Batch steps (4.3 to 5.2) are recorded as transactions of kind `BATCH`
  (`BATCH <class>#<method>` without proxy suffixes, `BATCH <group>.<name>`, `BATCH <job>.<step>`),
  kept apart from the HTTP statistics, Apdex and throughput. A job started inside another
  transaction is a `METHOD` step of it, and a chunk step with more steps than
  `sampling.profile.max-steps` is folded into summary entries instead of one step per item.
- Log correlation: log events created inside a transaction carry `argos.trace_id` and
  `argos.tx_id` in their MDC copy (Logback 1.2 to 1.5, Log4j 1.2 and reload4j, Log4j 2 with the
  garbage-free thread context map), also after the application's `MDC.clear()`, on executor
  threads of the transaction and through Logback's `AsyncAppender`.
- `capture.user-id.source: mdc:<key>` reads the user id from the MDC of the transaction's log
  events; a transaction without such an event is counted as `mdc_absent`.
- Custom method steps: `instrumentation.custom-methods` items record a `METHOD` step per call
  (`Class#method`, once through proxies), and `as-transaction: true` items begin a `BATCH`
  transaction when the thread has none. Items are applied from the first class loaded after the
  agent starts, a pattern over the class limit stops recording at once, and a pushed value with a
  forbidden item is rejected as a whole while a local one ignores only that item.
- Server metric `argos_ch_memory_tracking_bytes`: the memory the ClickHouse server tracks now
  (`system.metrics` `MemoryTracking`), read by the storage health job every minute.
- `instrumentation.app-packages` is derived from the main class when unset (`Start-Class`,
  `Main-Class` or the command line, top two package levels) and shown in the effective
  configuration and self-diagnostics.
- Sample app `shop-batch`: `POST /batch/run/{job}?detached=true` runs a job on its own thread and
  `GET /batch/executions/{id}` reports it; `SAMPLE_BATCH_PER_ITEM_SQL=true` runs one query per
  item. The shop apps' `/api/mdc-log` takes `clear`, `async`, `user` and `tag`.
- Slow transaction stacks: a transaction running longer than its slow threshold gets `STACK`
  steps sampled by the agent's watch thread (at most 10 threads per second, 5 samples per
  transaction 3 seconds apart, 64 frames, `class.method(file:line)`; one batched JMX call for
  platform threads, `Thread.getStackTrace()` for virtual threads). The cost is counted in
  `argos_agent_stack_capture_seconds_total` and the self-diagnostics, and the sampler turns itself
  off after ten cycles in a row over 50 ms.
- Error stacks: an exception that ends a transaction adds an `ERROR` step with up to 30 frames
  (`capture.stack-depth`) and sends its first application frame (`instrumentation.app-packages`,
  without the line number) as `error_top_frame_id`, so error groups get a representative stack and
  top frame from real agent data. `instrumentation.app-packages` now applies while the agent runs.
- `java -jar argos-agent.jar --check [--config <file>] [--json] [--classpath <dir|jar>...]`: a
  pre-flight check of the configuration, token, DNS/TCP/TLS connection, session start, clock
  offset, JDK, library compatibility of the application's class path and log directory, as a table
  or one JSON object, with exit code 0 (no failure), 1 (a failure) or 2 (usage error). Tokens are
  shown as `argos_****`; the check registers an instance named `<instance>-check` and ends it at
  once with `AgentBye`.
- `app.version` defaults to the `Implementation-Version` of the jar or WAR started with
  `java -jar`; it is sent in the session start and in JSONL records.
- Agent self-throttling: while the agent's threads use more than 1 % of the host's CPU in a
  minute, the profile `normal-rate` is halved and the event `SELF_CPU_HIGH` is sent; the rate
  returns after five calm minutes.

- Audit log API: `GET /api/v1/admin/audit` (administrators; time range, actor, action and target
  filters, cursor paging) and `GET /api/v1/admin/audit/export` (CSV, at most 10,000 rows); both
  reads are themselves audited. The event catalogue has 74 names; administration, configuration,
  command, token, login, agent authentication (`AGENT_AUTH_FAILED`, `AGENT_AUTH_BLOCKED`,
  `AGENT_SESSION_REJECTED`, rate-limited per address), migration and server start events are
  recorded. `argos.audit.sinks` adds JSON Lines files (`file:<path>`, rolled at 100 MiB, 10 files)
  and RFC 5424 syslog over UDP, TCP or TLS next to PostgreSQL; records PostgreSQL does not take go
  to `argos.audit.fallback-file`. Audit partitions are created ahead and dropped after
  `argos.retention.audit` (at least 90 days, also enforced in the database).
- Privacy deletion: `POST /api/v1/admin/privacy/deletions` with `user_id` or `ip`, `from`, `to`
  and optional `app_id` in the JSON body queues a job (at most 30 days per request, 5 requests per hour per administrator) that deletes the
  matching raw transactions and profile steps (plain and hashed user ids, masked addresses
  included) and reports its state, tables and deleted rows at
  `GET /api/v1/admin/privacy/jobs/{jobId}`. The target value is stored only as a SHA-256 digest.
- Retention settings: `GET/PUT /api/v1/admin/settings/retention` shows the effective retention per
  table and its source and changes it (shortening needs `confirm`); the server applies TTL changes
  at start, on change and with `argos-admin retention apply`, without rewriting parts on an
  extension. `GET/PUT /api/v1/admin/settings/privacy` changes the default client address mode.
- Emergency retention: from 90 % ClickHouse disk use the server drops one daily raw partition per
  minute (profile steps first, then metrics and statement statistics, then transactions; never
  today's partition or rollups) until use is below 85 %, records each drop as an event and an
  audit row, pauses inserts at 95 % (the write-ahead log keeps the data) and resumes at 93 %.
- Storage status: `GET /api/v1/admin/storage/health` reports parts, delayed inserts, free disk,
  query p99, the last TTL run, emergency retention and the dead-letter area;
  `GET /api/v1/server/health` reports disk use and certificate expiry. The server writes its own
  metrics every 5 seconds as application 0 for the collection status screen, and the
  `argos_ch_*`, `argos_server_disk_usage_ratio`, `argos_retention_emergency_drops_total`,
  `argos_writer_dead_letter_*`, `argos_audit_*` and `argos_privacy_jobs` series are exposed on the
  authenticated `/actuator/prometheus`.
- Dead-letter area: a block ClickHouse rejects three times with a schema or format error is moved
  to `argos.writer.dead-letter.dir` (owner-only files, at most 1 GiB, never deleted
  automatically) in a format that can be inserted again, and its rows are counted as
  `argos_collector_dropped_total{reason="dead_letter"}`.
- Collector TLS: the certificate and key reload without a restart when the files change
  (`argos.collector.tls.reload.watch`), through `POST /api/v1/admin/tls/reload` or
  `argos-admin tls reload`; open connections keep their session. Encrypted PKCS#8 keys are read
  with `argos.collector.tls.key-password-file`. `argos_server_tls_cert_expiry_seconds` feeds the
  certificate expiry alert template.
- `argos-admin` commands: `migrate`, `config effective|check`,
  `cleanup instances|dictionary|commands`, `token issue|revoke|rotate`,
  `setup-token regenerate`, `tls reload`, `retention show|apply`, `secrets rekey` (alias
  `master-key rotate`), `bundle` and `version`, all with `--json` and audited
  (`docs/ops/admin-cli.md`). `argos-admin bundle` writes a diagnostic archive (owner-only) with
  masked logs and configuration, schema history, ClickHouse system tables and instance and token
  summaries.
- Hashed user ids: each application has a random user id salt, sent to agents in the session
  start, so `capture.user-id.mode: hashed` works, and user id search finds hashed rows from the
  plain value.
- `argos.collector.public-address` sets the collector address shown in the first-application
  step of the setup wizard (default: the browser's host and port 9100).
- Rollup rebuild, consistency checks and Apdex reapply write the audit events `ROLLUP_REBUILT`,
  `CONSISTENCY_CHECKED` and `APDEX_REAPPLIED`; `argos.ops.reconcile.enabled=false` turns the
  nightly consistency job off.
- Administration screens under `/admin`: applications (create, edit, delete, install guide with
  the `-javaagent` options, `argos-agent.yml`, the `--check` command and a canary checklist),
  pending agent registrations (approve with a token shown once, or refuse), instances (archive,
  delete archived ones, compatibility and configuration drift markers) with a collection status
  ranking tab (dropped data, ingest lag, clock skew, excluded transactions), agent tokens (issue
  with an expiry shown once, rotate with a 7-day grace, revoke with the number of sessions it
  ends, expiry warnings), configuration changes (current effective configuration, required
  reason, diff preview, targets, per-instance results with refused keys, history, revert) and the
  kill switch behind a confirmation dialog, privacy (per-instance capture modes, default IP mode,
  deletion requests with job status, retention settings), users and roles (create with an initial
  password shown once, roles, sessions, unlock), the audit log with filters and a server CSV
  export, and version and open source license pages. Menus follow the role matrix; every screen
  is a lazy route chunk.
- Global search at `/search`: a transaction id or trace id opens the record directly, `user:`
  and `req:` search the selected range (up to 24 hours), other text lists matches, and a user
  search with no result says when user id capture is off.
- `GET /api/v1/about` (server version, commit, protocol version, agent version counts, uptime)
  and `GET /api/v1/about/licenses` (server, UI and agent third-party lists; a section reports
  `not_generated` when the build carries no list).
- `App.tokens_active` in the applications API, and `default_thresholds_ms` in
  `GET /apps/{appId}/active` from the new `argos.ui.active-thresholds-ms` setting (default
  1000, 3000, 8000 ms): the active transactions screen uses it unless the viewer set their own.
- The dashboard's "N excluded" note links operators and administrators to the collection status
  ranking.
- Server load test `./gradlew serverLoadTest -Pbench.machine-profile=<id>
  [-Pserver.load.profile=full|smoke|mini] [-Pserver.load.publish=true]` (development only): fake
  agents at protocol level drive the server, PostgreSQL and ClickHouse (5,000 transactions, 50,000
  profile step rows and 10,000 statistics rows per second for one hour at full scale) while ten
  dashboard users poll every 5 seconds; then the attacks of the test design under load (gzip bomb,
  oversized batches, dictionary flood, instance flood), the memory cost of idle agent sessions and
  the unauthenticated Hello flood. The report `docs/bench/server-load.md` gives ingest lag, WAL
  fsync latency, query latency, ClickHouse parts and delayed inserts, server resident set, heap,
  off-heap, threads, container peaks and the budget proposals, with PASS/FAIL only for the full
  profile on the target machine; sent = stored, OOM 0 and the ClickHouse memory settings are
  checked in every profile.
- Nightly dictionary clean-up: the server deletes dictionary entries not seen for 90 days every
  night (`argos.ops.dictionary-cleanup.cron`, default `0 30 3 * * *` in the server time zone;
  `argos.ops.dictionary-cleanup.enabled`, default `true`), 10,000 rows per statement, and forgets
  the deleted entries in its cache so that a later reference asks the agent for the text again.
  `argos-admin cleanup dictionary` uses the same statement.
- Agent protocol: `AgentHello.check_only` (optional field 26, backward compatible). The server
  answers such a Hello after its token, application and version checks but registers no instance,
  keeps no session, tracks no state and evaluates no alert.
- Instance events: the server records a `start` event the first time a new agent process (a new
  agent epoch) connects; a reconnect of the same process, also after a server restart, adds none.
- Tag-triggered 0.x release pipeline (`.github/workflows/release.yml`, GitHub-hosted runners, all
  actions pinned to commit SHAs): release gates, two independent builds compared for byte-identical
  output, CycloneDX SBOMs of the agent (before shading), the server and the UI scanned for Critical
  and High vulnerabilities against `docs/security/cve-exceptions.md`, GPG detached signatures with
  the project release key (`keys/`), cosign keyless signatures and GitHub artifact attestations,
  `SHA256SUMS`, release notes from this changelog, a draft GitHub pre-release, and linux/amd64 +
  linux/arm64 images `argos-server`, `argos-demo-app` and `argos-demo-load` on GHCR with a Compose
  bundle pinned to their digests. `./gradlew releaseArtifacts` assembles the release files and
  `test/release/verify-reproducible.sh` checks reproducibility locally.
- `deploy/verify-release.sh [--offline] [<version>] <dir>` checks a downloaded release: checksums,
  the GPG signatures against the release key fingerprint and, online, the cosign signatures and
  attestations. See `docs/install/verify-release.md`.
- `java -jar argos-server-<version>.jar --version` prints the server version, commit and protocol
  version without starting the server.
- The server jar and image carry `LICENSE`, `NOTICE`, `THIRD-PARTY-NOTICES`, `argos-deps.txt` and a
  CycloneDX SBOM; the demo app image carries its own notices and dependency list.
- Version and licenses screen and `GET /api/v1/about/licenses` show the real server, agent and UI
  component lists, generated at build time from the same data as `argos-deps.txt`.
- `docs/compatibility.md`: version policy, the agent and server version range, the public contracts
  (configuration keys, REST and WebSocket API, agent protocol, metric names, webhook payloads, CLI
  exit codes, directories), deprecation, forward-only schema migrations and the tests that guard
  them.
- `.github/scripts/branch-protection.sh` applies the branch protection ruleset of `main` and
  `release/*` (required checks of the pull request workflows, code owner review, linear history, no
  bypass), enables Discussions and private vulnerability reporting, and requires approval of fork
  pull request workflows. A maintainer runs it with `gh`; `--dry-run` prints the exact calls.
- Agent configuration key snapshot: `AgentConfigKeySnapshotTest` fails when a public agent key, its
  type, default, remote flag or environment variable name changes until
  `agent-config-keys.txt` is updated on purpose.
- Repository checks for the project files (file set, headings, links, no personal data) and for
  `CODEOWNERS` and `labeler.yml` (owned core paths equal the `needs-matrix` paths), run by
  `.github/scripts/test/run-all.sh`.
- Discussion forms for Q&A, Ideas, Show and tell and Korean.
- Security documents under `docs/security/`: a draft threat model (trust boundaries, attackers,
  STRIDE table with the tests behind each control, the closed list of remote commands and the
  accepted residual risks) and an OWASP ASVS 4.0 level 2 checklist skeleton that maps each item to
  its design clause and test ID. Both are confirmed at Gate 2.
- Security test catalogue: `test/security/sec-gate1.tsv` maps every Gate 1 security requirement
  to its test IDs, test layer and run command, and the server security suite fails when a
  requirement is missing or a listed test ID no longer exists in the test sources.
- Security suite additions: a personal-data seed run (10,000 requests of the PII seed set through
  a real agent, then a search for the seed sentinels, including the real-shaped phone, resident
  number and card values that the exception-message seeds carry, over every ClickHouse string
  column, a PostgreSQL data dump, the server and agent logs, alert webhook and e-mail payloads and
  every CSV export, with a masking control on the stored error groups, a positive control and the
  privacy deletion API; `-Psecurity.pii.requests` sets the request count, 2,000 in the pull
  request job), a
  testssl.sh scan of the collector TLS port, and further webhook destination forms (alternative
  IPv4 and IPv6 spellings, redirects to private addresses).
- UI end-to-end security: an XSS seed sweep that loads every route with the seeded payloads at
  each stored location, and a fresh-install project (`pnpm -C ui e2e:fresh`) that runs the setup
  wizard against a real server that has no administrator yet.
- Pull request checks: an `sbom-scan` job (CycloneDX SBOMs of the agent, server and UI scanned
  with the release scripts and the digest-pinned Trivy), the fresh-install project in the `e2e`
  job, and a workflow policy rule that keeps `securityTest` in its own job.
- Overhead bench harness, full protocol (development only, never shipped): agent thread CPU,
  direct memory and premain time taken from the agent's self-diagnostics snapshot (the `jcmd`,
  NMT and banner values stay as cross-checks and fallbacks, with the source shown in the report);
  an OpenTelemetry Java agent reference variant (version and SHA-256 pinned, fetched only by
  `test/bench/fetch-otel-agent.sh` into `test/bench/build/otel`) that exports to an OTLP black-hole
  receiver on loopback; a `grpc` set whose transport cost is reported next to the no-op verdicts;
  loader-side socket errors make a run INVALID instead of FAIL (provisional rule).
- Bench reports: regression baseline auto-selection (`publish --baseline auto`: the newest
  approved report with the same machine profile, app, JDK, exporter and encoding, otherwise NOT
  COMPARED with the reason), `latest.md` and a trend page with SVG charts (`--latest --trend`,
  `bench.sh trend`), a Gate 1 fragment for T-NFR-01..04 and T-NFR-26..30 (`bench.sh gate1`, no
  PASS without numbers, INVALID carried through, the items a person still has to measure), and a
  noise calibration command (`bench.sh noise`: off-run CPU variation, A-A intervals and the
  minimum detectable effect).
- Weekly overhead bench workflow `.github/workflows/bench.yml` (schedule and manual dispatch only,
  never on pull requests): the main and startup sets on the dedicated `argos-bench-app` runner,
  then a GitHub-hosted job opens a pull request with `docs/bench/<date>-<commit>.md`; an
  actionlint configuration lists the custom runner label.
- Supply chain checks in continuous integration (`docs/security/supply-chain.md`): the pull
  request `sbom-scan` job also builds the server image and scans it with the same digest-pinned
  Trivy and exception list (`test/release/trivy-scan.sh --image`); a weekly workflow
  (`.github/workflows/sbom-rescan.yml`) rescans the agent, server and UI SBOMs, the server and demo
  images and the latest release SBOMs with fresh vulnerability data, fails on exceptions past their
  review date (`check-sbom.sh --review-dates fail`) and opens or updates a `kind/security` issue;
  CodeQL uses a configuration file with the `security-extended` queries; the secret scan covers the
  full history weekly.
- Workflow policy rule W8 for self-hosted runners (`check-workflows.sh`): such jobs run only on
  push to `main`, `release/**` or `v*` tags, on a schedule or by manual dispatch, behind a trusted
  ref guard, without persisted checkout credentials or write permissions, and with secrets only
  through the `trusted` environment; `check-workflows.sh --simulate <event> [--ref] [--fork]` shows
  which jobs a fork pull request or a feature branch would run.
- Dependency verification lint (`.github/scripts/check-dependency-verification.sh`): Gradle
  verification metadata stays strict (no lenient or off mode, no regeneration in scripts or
  workflows) and every `pnpm install` uses `--frozen-lockfile`.
- Dogfooding guides (`docs/dogfooding/`, procedure also in Korean): the rollout procedure (pre-flight
  check, registration and token, one canary instance, before/after comparison, expansion one
  instance at a time, kill switch and full rollback, server outage drill), the daily and weekly
  operating checklist, and templates for the operating log, the issue log, the comparison table
  (latency p50/p95/p99, error rate, CPU, heap, GC, startup time, measured outside Argos) and the
  acceptance record.
- Read-only daily operating report `deploy/compose/ops-report.sh` (`--since`, `--date`,
  `--backup-dir`): one Markdown snippet with the containers, the nightly consistency check of a
  day (`reconcile_results`, read as `argos_backup`), ingest lag and drops, disk, alerts, instances,
  certificate and token expiry and the newest backup set. It prints no names, tokens or addresses,
  writes nothing and sends nothing; exit 0, 1 (a section failed) or 2 (usage error).
- Field reports (`docs/field-reports/`): where public, anonymized dogfooding summaries go, the
  anonymization checklist and a summary template. Operating records stay in a private repository.
- Upgrade notes for 0.1 (`docs/upgrade/0.1.md`, included in the release notes): error groups split
  once after the agent upgrade (the fingerprint now includes the top application frame) and again
  whenever `instrumentation.app-packages` changes; error counts and rates do not change.
- Compatibility matrix runner: `test/matrix/matrix.yaml` defines every combination (63 rows:
  Spring Boot 2.7, 3 and 4 on JDK 8 to 25 with and without virtual threads, the heavy and batch
  apps, the javax and jakarta WARs on standalone Tomcat 9, 10.1 and 11, nine JDBC databases,
  routing data sources, JaCoCo, OpenTelemetry and devtools next to the agent, Jetty and Undertow,
  transport variants and module boundary versions). `./gradlew matrixTest -Pmatrix.combo=<id>` or
  `-Pmatrix.group=<group>` runs rows one at a time through the agent test harness; each row writes
  `build/matrix/<id>.json`. New matrix tests: the smoke sequence (startup, endpoint catalog, outgoing
  calls, async kinds, exclusions, transform baseline, no `IllegalAccessError`, thread dump, virtual
  threads), 50 WAR redeploys through the Tomcat manager with class loader and log checks, a JSP
  forward, coexistence with another `-javaagent`, service names of unmapped static paths and a
  direct `GET /error`, and TLS 1.3 from JDK 8u261+. `bash test/matrix/fetch-coexist-agents.sh`
  fetches the pinned coexistence agents.
- Generated compatibility table `docs/compatibility-matrix.md` (`./gradlew
  :agent:agent-testing:matrixReport`): ○ verified, ✗ failed, △ not verified with the reason (not
  run, skipped, a missing database or JRE, or an unverified combination), ◎ community verified
  (`test/matrix/community-reports.yaml`). A combination is never shown as verified unless it ran
  and every required test passed.
- Nightly workflow `.github/workflows/nightly.yml` on the self-hosted `argos-matrix` runner
  (schedule, manual dispatch, pushes to `main` and `release/**` only): the matrix by group, the
  server integration tests with the upgrade check, the full security suite, every sample app
  variant, the Compose and demo smokes, then the compatibility report.
- Sample apps: `SAMPLE_CONTAINER=tomcat|jetty|undertow` (Boot 2: Jetty 9.4, Undertow 2.2; Boot 3:
  Jetty 12.0, Undertow 2.3; Boot 4: Jetty 12.1), `SAMPLE_DB=tibero|altibase|cubrid|db2` with the
  vendor driver from `SAMPLE_JDBC_DRIVER_DIR`, catalog endpoints `GET /api/stream`
  (`StreamingResponseBody`), `/api/any` (no method condition) and `GET /api/jsp-forward` (WARs), a
  JSP in each WAR, cleanup of JDBC drivers and thread locals on undeploy, and a devtools variant of
  shop-boot3 (`:sample-apps:shop-boot3:sampleAppDevtoolsJar`).
- Nightly error group clean-up: the server deletes error groups that did not occur for 90 days
  every night (`argos.ops.error-group-cleanup.cron`, default `0 45 3 * * *` in the server time zone,
  after the consistency check and the dictionary clean-up; `argos.ops.error-group-cleanup.enabled`,
  default `true`), 10,000 rows per statement. A deleted group that occurs again is recorded again as
  a new group.
- The nightly workflow opens a pull request with the regenerated `docs/compatibility-matrix.md`
  (GitHub-hosted `publish` job after the report; needs the repository setting that lets GitHub
  Actions create pull requests).
- Traceability catalogue check `./gradlew checkTraceability`: every test ID used in the repository
  is in the test catalogue (`docs/18-test-design.md` appendix A), every test named in the
  requirement mapping table exists, every data accuracy (D-01 to D-26), non-functional (N-xx) and
  stage-M security requirement has a test or a registered non-test evidence
  (`test/traceability/evidence.yaml`), and every ID on the Gate 1 evidence page is catalogued. It
  fails with the differences listed (`build/reports/traceability-check.md`).
- `traceability` pull request job (required check): runs the catalogue check, the traceability
  report and the Gate 1 report without test results (everything NOT RUN) and keeps the reports as
  artifacts.
- Gate 1 evidence page `docs/gates/gate1-evidence.md` (each Gate 1 row with its evidence test IDs,
  where the result comes from, the command and the items a person confirms) and `./gradlew
  gate1Report` (`docs/bench/gate1.md` with `-Pgate1.publish=true`): the Gate 1 non-functional rows
  from approved dedicated-machine reports only, with the warm and cold conditions of the query API
  targets shown separately.
- Shell test results: the script test runners write TAP files to
  `build/test-results/shell/<suite>/<script>.tap` (`test/traceability/shell-results.sh`), and
  Vitest writes JUnit XML to `ui/build/test-results/vitest/junit.xml`.
- Chaos tests `./gradlew chaosTest -Pbench.machine-profile=<id> [-Pchaos.profile=short|full]
  [-Pchaos.scenarios=...] [-Pchaos.publish=true]` (development only): shop-boot3 with the agent,
  a pinned toxiproxy container, the real server, PostgreSQL and ClickHouse under a fixed-rate load,
  one fault per scenario (server down, 500 ms latency, 10 % loss with an optional tc netem variant
  on Linux, server errors and quota, agent log disk full, DNS failure, TLS host name mismatch and
  skipped verification, ClickHouse paused, PostgreSQL reset). Invariants (collection resumes, agent
  ERROR 0, exact drop accounting, no duplicates, drops and gaps shown) are always judged; timing
  and p99 verdicts only on the dedicated runner with the full profile. Report
  `docs/bench/chaos-<date>.md`; weekly workflow `.github/workflows/chaos.yml` on the self-hosted
  `argos-matrix` runner.
- Soak test `./gradlew soakTest -Pbench.machine-profile=<id> [-Psoak.duration=72h]
  [-Psoak.tps=500] [-Psoak.vt=true] [-Psoak.publish=true]` (development only): shop-boot3 and
  shop-batch with the agent against the real server for 72 hours, sampling the agent's heap,
  native memory, threads and file descriptors, the server's memory and WAL, ClickHouse parts and
  disk, the nightly consistency check, alerts and p99, with OOM evidence. Report
  `docs/bench/soak-<date>.md`; manual workflow `.github/workflows/soak.yml` on the self-hosted
  `argos-bench-app` runner. Release notes keep saying that the 72-hour soak and the chaos tests
  were not run until a valid run on the dedicated runners exists.
- Server failure injection for tests: the development-build key `argos.testing.ingest-fault-file`
  names a file whose content (`UNAVAILABLE`, `INTERNAL`, `RESOURCE_EXHAUSTED` or `QUOTA`, with an
  optional `:ratio`) makes the collector refuse or quota-drop that share of data batches. Release
  builds ignore it.
- Agent: a retransformation of already loaded classes that the JVM refuses is now logged as a WARN
  (`retransformation of <n> already loaded class(es) failed ...`, at most one line per minute)
  instead of passing silently; those classes stay uninstrumented and the application is unaffected.
- Operations runbook `docs/ops/runbook.md`: where to look, instance states, what the agent does when
  it cannot deliver, 14 symptoms with causes, checks and actions, and what an operator sees and does
  in each chaos scenario.

- One-command installation (ADR-0010 C-272): `deploy/compose/argos-install.sh --domain <name>
  --cert <full chain> --key <key> [--chain <file>] [--tz <zone>] [--image-tar <file>]`, or
  `--self-signed-tls` for an evaluation. It checks the prerequisites and the certificate (names
  including wildcards, key match, CA first, expiry, missing intermediate certificates, encrypted
  key), converts the key to PKCS#8, places `tls/server.*` and `tls/proxy.*` with their modes and
  owners, loads the server image, runs `argos-env-init.sh` with the HTTPS proxy settings
  (`ARGOS_PROXY=true`, 8080 on `127.0.0.1`, `ARGOS_TZ_DISPLAY`), starts the stack, runs `smoke.sh`
  and prints the next steps. Running it again keeps every secret and all data. Exit codes 0, 1, 2.
- Installation bundle: `deploy/compose/offline-bundle.sh bundle` writes `argos-<version>.tar.gz`
  with `argos-install.sh` at the top, the server image, the agent tarball, the committed `deploy/`
  tree, a README and `SHA256SUMS` (checked by the installer), for a host with Internet access.
- Agent download (ADR-0010 C-273): the server serves the agent of its own version without sign-in at
  `/downloads/argos-agent.tar.gz` (`argos-agent/` with the jar, `install.sh`,
  `argos-agent.yml.example` and `README`) and `/downloads/argos-agent.jar`, with an ETag of the
  SHA-256, `Cache-Control: no-cache` and at most 8 concurrent downloads (429 beyond). The tarball is
  built by `./gradlew :agent:agent-dist:agentTarball` and packed into the server boot jar and image.
- Agent installer `install.sh` (in the agent tarball; guide `docs/install/agent.md`): `sudo
  ./argos-agent/install.sh --app <name> --user <user> --server <host>:9100 [--env] [--dir]
  [--ca-file] [--token-file]` asks for the token (never an argument), writes the token (0600),
  `argos-agent.yml` (0640, only when missing) and the directories (0750, logs 0700) owned by the
  application's user, runs the pre-flight check as that user and prints the `-javaagent` option with
  hints for `java -jar`, a Jenkinsfile, Tomcat and systemd. Upgrades install
  `versions/<version>/argos-agent.jar` and switch the link `argos-agent.jar` atomically, never
  touching a jar a running JVM has open, keep the last 3 versions, and offer `--status` (JVMs that
  still run an older version) and `--rollback`.
- Agent 1-second active summary for the live console (ADR-0011 C-329 (5)). Between the full active
  snapshots (every 5 seconds, unchanged) the agent sends, once a second, how many transactions run
  and how long each has run (`ActiveTransactionSnapshot.summary_only` and `elapsed_ms`, the 500
  longest, descending), without any other detail. It sends them only to a collector that announces
  the feature `active_summary` and never on the tick of a full snapshot; the collector does not
  store them. New agent key `active.summary-interval-ms` (default `1000`, `0` turns it off, otherwise
  1000 to 5000, remote by default: it joins the default `remote-config.allow`).
- Agent key `sampling.profile.normal-max-per-second` (default `50`, `0` = no cap, at most 10,000,
  remote through `sampling.**`; ADR-0011 C-330): at most this many normal transactions per second
  keep their profile on one instance; errors, slow transactions and transactions with a JDBC
  resource issue are never held back by it. The agent self metric
  `argos_agent_profiles_capped_total` (also in the self-diagnosis) counts the normal transactions
  the cap left without a profile.
- Live console pulse (ADR-0011 C-329 (4)): the WebSocket topic `pulse` (params `apps`, 1 to 12)
  pushes one 1-second window a second per application: transactions, average, errors, active count
  and the elapsed times of the running transactions (the 200 longest) per instance, with its state.
  A second closes 1.5 seconds after its end and rows that arrive later are left out. The server
  keeps the last 600 seconds per application in memory: `GET /api/v1/live/pulse?app=..&seconds=..`
  (with `meta.since`, the first window since the server started). A subscription or request that
  names an application the user cannot see is refused (`forbidden` / 404). The collector announces
  `active_summary` and keeps each instance's latest 1-second summary in memory only.
- XLog depth (ADR-0011 C-331): `GET /api/v1/apps/{appId}/xlog` and the WebSocket `xlog` topic take
  `fields` (`sql_time_ms`, `ext_time_ms`, `cpu_time_ms`, `dbc_wait_ms`, `sql_count`, `ext_count`)
  and return those columns next to the points; `GET /api/v1/apps/{appId}/xlog/groups` groups the
  transactions of a dragged rectangle (`y` one of those columns or `elapsed_ms`) by service,
  instance, user, IP, trace, error or status (user and IP only when an instance collects them).
  `POST /api/v1/apps/{appId}/xlog/summary` and the `POST /api/v1/apps/{appId}/transactions/search`
  filters take the same `y`, `y_min` and `y_max`, so a drag in another column narrows the summary
  and the list too.
- Menu display setting (ADR-0011 C-332 (1)): `GET /api/v1/ui/menu` lists the areas and screens an
  administrator hid and the beta screens; `PUT /api/v1/admin/ui/menu` (administrators, audited
  `UI_MENU_CHANGED`) changes them. Hiding is display only, not a permission; the overview, admin
  and live console cannot be hidden.
- Live console screen `/live` (ADR-0011 C-329 (1)-(3)), the first item of the overview area: a
  status strip, an active equalizer per instance (running transactions stacked by the viewer's
  elapsed thresholds, 30-second average line, a click opens the instance's running transactions),
  the live XLog of every chosen application, 1-second lines for TPS, average response time, errors
  and active over the last 10 minutes (per application or total), instance resources and the alert
  and event panels. Up to 12 applications (`apps` URL key, default: the busiest visible ones); a
  missing second is a gap and a stale badge shows after 10 s. Opens dark while the theme preference
  is "system", supports `?kiosk=1` and a 1920x1080 wall layout.
- Menu visibility in the UI (ADR-0011 C-332): the side menu leaves out the areas and screens an
  administrator hid (hidden screens still open by address, with a note) and marks beta screens;
  administrators choose them in the "Menu visibility" card of Administration > Configuration.
### Changed

- The host agent configuration uses the component names of otelcol-contrib 0.166.0
  (`host_metrics`, `resource_detection`, `otlp_grpc`), so the collector logs no deprecation
  warnings, and skips read-only and virtual file systems (`iso9660`, `squashfs`, `udf`, `erofs`,
  `cramfs`, `efivarfs` and similar); the server also ignores them when an older configuration
  sends them, so a mounted ISO no longer fires the disk usage alert (ADR-0011 C-341 (5)). Run
  `install.sh` again to get the new configuration.
- A privacy deletion without an application also removes the host log lines whose attributes hold
  the user id or address (the client address, the `X-Forwarded-For` and upstream lists), in full
  and masked form (ADR-0011 C-340).
- The `os` tag of a host agent host is the distribution name and version, for example
  `Rocky Linux 9.4`, instead of the whole `os.description` with the kernel build line
  (ADR-0011 C-341 (5)).
- The `kafka_consumer_lag` alert template takes the last value of a 1-minute window held for 5
  minutes instead of the largest value of 5 minutes, so it fires while the lag is there and not
  after it cleared (ADR-0011 C-341 (2)). Rules already made from the template keep their settings:
  apply the template again or edit the rule to change them.
- The start page after sign-in (`/`) is the live console (`/live`) instead of the overview, which
  stays at `/overview` as the next item of the overview area (ADR-0011 C-329 (1)).
- Every normal transaction keeps its profile by default (ADR-0011 C-330): the agent default of
  `sampling.profile.normal-rate` goes from `0.1` to `1.0`, within the new cap of 50 normal profiles
  per second per instance (`sampling.profile.normal-max-per-second`). Clicking any XLog point shows
  its steps. **The profile storage grows after the agent upgrade**: an instance with 50 or more
  requests per second sends about 50 normal profiles a second instead of 10 % of its requests (with
  500 transactions per second on 50 instances, profiles take about 8.3 GB a day instead of about
  1 GB). The agent's CPU guard still halves the rate (1.0 to 0.5) when the agent threads use more
  than 1 % of the host CPU. To go back, set `sampling.profile.normal-rate: 0.1` (locally or as a
  remote change); see `docs/upgrade/0.1.md`.
- The left menu opens only the current area (docs/26 chapter 1, ADR-0011 C-325). Clicking another
  area's heading opens it for a while (one at a time) and it closes when the current area changes;
  nothing is stored per user any more, and the default folded areas are gone. The infrastructure
  area's heading is Network.
- Network addresses (ADR-0011 C-327): `/network` is now the area overview and the device list moved
  to `/network/devices`; the trap screen joined the events screen as its trap view; a device's
  Neighbors tab is now the Connection tab. Old addresses (`/network?...`, `/network/traps[/:id]`,
  `tab=neighbors`) open the new screens and keep working until 1.0.
- One database's tabs (ADR-0011 C-326): Sessions, Blocking and Deadlocks are one Sessions and locks
  tab (now and history views, a deadlocks section) and Plans is Plan changes. Old `tab=activity`,
  `blocking`, `deadlocks` and `plans` addresses open the new tabs and keep working until 1.0.
- Server-room editing saves once per session instead of on every change (ADR-0011 C-328); see the
  editor v2 entry under Added. A side-mounted 0U PDU is not modelled; use the 1U horizontal PDU
  type.

- Visual language v2 for every screen (docs/15 section 13.2, ADR-0011 C-324): a new light palette
  (white cards on a blue-grey canvas, one brand blue, eight chart colours checked for contrast and
  neighbour hue) and a control-room navy dark theme, a Korean-first font stack that uses Pretendard,
  Apple SD Gothic Neo, Noto Sans KR or Malgun Gothic when installed (no font is bundled or
  downloaded), uniform 44px panel header bands, one-line summary strips instead of loose text rows,
  a light fill under one- and two-line time series, screen titles at 20px and key figures at 26px,
  and wall displays (kiosk and TV mode) that open dark when the theme follows the system. Data,
  behaviour, links and the XLog point and step colours are unchanged.
- Notification destinations: the allowed private ranges are now `argos.alert.allow-cidrs`, for
  every channel type including SNMP receivers (ADR-0011 C-316). `argos.alert.webhook.allow-cidrs`
  still applies together with it and logs one warning at start; rename it. An unknown channel
  type is answered with 422 (was 400). A refused channel setting of the new types is a 422
  `invalid_request` with the field (`body_template`, `headers`, `auth_protocol`, `base_oid`, ...).

- Instance down detection is faster and tells a paused JVM from a dead one (ADR-0011 C-320,
  C-321): agents heartbeat every 5 seconds (30 before); an instance whose agent connection closes
  without a shutdown notice is "Suspected down" at once and Down 15 seconds later, one that stops
  sending heartbeats is "Suspected down" after 12 seconds and Down after 20 (60 and 180 before).
  An instance whose agent recently reported a long GC pause, a full heap after GC, a high GC time
  share, a stalled watch tick or a running heap dump or GC command is "Busy" instead (purple,
  hourglass) for up to 60 seconds, and its pause is drawn as a purple hatch on the charts instead of
  a collection gap (`pauses[]` of the collection health, dashboard and XLog responses); suspicions
  shorter than 10 seconds are no collection gap. The "Not responding" state is now named
  "Suspected down" (the API value stays `STALE`); the worst-first order is DOWN, Suspected down,
  Busy, Warning, Up, and Busy instances are not counted as up. Instances report `state_cause`,
  `state_since` and `liveness` (recent GC pause, heap after GC, stall, heartbeat interval); every
  state event carries its cause and a recovery its confirmed cause, also named in the RESOLVED
  notification. The new recommended alert template "Instance unresponsive (busy)" (warning) fires
  on Busy; "Instance down" fires on Down only (never on the suspicion) and, like every event
  rule, now honours its rule's `for`. Five or more suspected-down or busy periods within 10
  minutes add the warning "Connection flapping". After a server restart the stored states are
  kept for 60 seconds and instances that did not reconnect become Down. The server closes a
  silent session with the new `LIVENESS_TIMEOUT`, and agents reconnect after an unexpected loss
  at 0.5, 1, 2, 4 and 8 seconds. New settings `argos.collector.suspect-after` (the former
  `stale-after` still works with a warning), `down-after-close`, `busy-max`,
  `busy-evidence-window`, `startup-grace`, `session-idle-timeout` (90 s, no longer three
  heartbeat intervals) and `outage-min`; the start refuses inconsistent values. The server never
  probes application hosts to decide.

- Muting an alert (ADR-0010 C-285 (2)): a mute no longer freezes the alert's evaluation. The
  alert keeps its state and history, and only its notifications are held, like a maintenance
  window; the `/api/v1/alerts/mutes` API keeps its shape and stores mutes as maintenance windows
  of origin `mute` (existing mutes that ended within 30 days move there; the `mutes` table is
  dropped by V025). Viewing the result of a command issued by the server itself (an automatic
  capture) needs the operator role on its application (SEC-97).
- Web UI readability, foundation of design round 5 (ADR-0010 C-283): a larger type scale with no
  text below 12px anywhere, chart axes and the XLog canvas included (body and table body 14px,
  secondary text 13px, labels, badges and table headers 12px, card titles 15px, key figures
  24px, screen titles 22px), more line spacing for Korean text (1.6), and comfortable 32px table
  rows (24px for dense tables; the overview table keeps 20px rows so that 30 applications still fit
  1366x768 without scrolling). Clipped collected values (SQL, URLs, names, messages) no longer use a
  native tooltip: hovering or focusing one opens a card with the full value and a Copy button.
- Web UI readability of the monitoring and analysis screens (design round 5, ADR-0010 C-283):
  overview tiles give the application name its own line (status and the most severe firing alert
  share the first line, "N not up" only for a partial outage), values show the number bold and the
  unit small, at most four tiles per row on wide screens; the 30-application overview table keeps
  160px for the name (abbreviated status "Not resp.", short deploy time "17h ago", sorting from the
  toolbar) and still fits 1366x768; firing-alert rows give the rule name a full line; the dashboard
  header shows the same application state as the overview (worst live instance) and "Instances 5/6
  up" jumps to the instance that is not up; the event types of the dashboard charts are explained
  once above them; instance names keep their distinguishing end ("order-api-7d9…-x2k4p") in the
  dashboard, active transactions, explorer, transaction and trace views; the explorer shows simple
  exception class names; the trace view has one primary action (Open logs) with a More menu, a copy
  button after the trace ID and a styled Timeline/Logs switch; copy buttons for the transaction ID
  and request URL; the XLog offers the log axis when a few very slow requests flatten the rest;
  titled comparison charts and readable custom-dashboard number thresholds.
- Web UI readability of the statistics, logs, alerts, reports and search screens (design round 5,
  ADR-0010 C-283): the active alerts of the alert history use the full card width (rule name on its
  own line, the row opens where the alert happened, Acknowledge always in view) with the channel
  status as a strip under them (failing channels first, relative times with the exact time as a
  tooltip); state transition, notification policy, alert rule and report schedule rows grow with
  their content instead of overlapping the next row (application over target, rule names on two
  lines, the earlier state as quiet text before the new state, one delivery or channel per line),
  and the notification channel and report schedule tables fit 1366x768 without sideways scrolling.
  The rule editor has one primary action (Save; clone, template and delete in a More menu) and its
  selects match the other selects. The Logs screen keeps its filters in the URL (levels, instance,
  logger, search text and match mode survive reload, back and shared links), shows the levels as
  colour-coded toggles with their line counts (also the legend of the bars), gives the bars a value
  axis and time labels, zooms to a bar on click and names the time zone of the times. Statistics
  lists start with the ranking table in the first screen (the application trend is folded until
  "Show charts", remembered in this browser; opened, its three charts share one event legend);
  service, host and exception class titles have copy buttons and an error group links to its error
  log lines. Reports show outages as minutes ("0m", not "0ms") and their trend bars have a value
  axis and hour labels ("14:00"); an empty search offers to search the value as a user or request
  ID.
- Web UI readability of the instance, administration, account and setup screens and the shell
  (design round 5, ADR-0010 C-283): the instance screen puts what needs attention next to its state
  (old agent, clock skew, drops, disabled modules), shows its facts as label-value rows (the tabs
  now start in the first screen at 1366x768) with the time of the last JVM crash, and opens the
  metrics tab with a health strip (heap of its maximum, GC pause and longest pause, threads, CPU,
  busiest connection pool, each saying "High" when it needs a look); every instance chart legend
  shows the latest values; the Commands tab separates the commands that only read the JVM from
  those that change or load it. The agent token and instance administration tables fit 1366x768
  without sideways scrolling (the state column says when a token expires soon or is in its rotation
  grace, the last use is relative, the instance name keeps its distinguishing end and opens the
  instance). Times in tables name the browser time zone in the column header ("Time UTC+9"), the
  time range panel shows the range in clock times with the zone, and an absolute range shows it on
  the button. The side menu folds every group (alerts and administration start folded, the current
  screen's group is always open, choices are kept in this browser) and uses shorter labels for long
  names. The setup wizard shows a numbered stepper. Every audit event has a readable name
  (including "Application access changed"); the actor type is an icon. Short administration tables
  use the comfortable row height. Application and environment names are no longer copied into
  native tooltips by the selects.
- Web UI round 2 and 3 redesign (ADR-0010 C-271): shared page header, cards, notices, empty
  states, selects, segmented controls, switches and row menus on every screen; tables size their
  columns by content (no horizontal page scroll at 1366, headers never cut); numbers without a space
  before the unit, fixed decimals per column, changes rounded before their arrow and colour,
  ratio changes in percentage points, very large changes as a multiple ("×12"), changes from fewer
  than 30 samples greyed; one status vocabulary (Up, Warning, Not responding, Down, Unknown);
  24-hour time axes and table times; Korean text wraps between words.
- Charts: one colour per metric across screens (p95 is now teal, distinct from the error red),
  horizontal grid only, axis tops rounded to a tick, p99 hidden by default on response-time charts,
  the still-filling last bucket drawn dashed, event markers quiet on secondary charts.
- Side menu and top bar: the active item stays in view; About and Open-source licences moved to the
  account menu; the application, environment and time controls are disabled with a reason on
  screens where they do nothing; the application selector is enabled on global screens.
- Web UI shell (ADR-0010 C-263): the application and environment selectors form one joined
  control; zoom in, zoom out and "now" moved into the time range panel (and stay on the `+`, `-`
  and `n` keys). The side menu is grouped as All, Monitoring, Analysis, Alerts, Administration
  (foldable) and About; on screens without an application the application screens stay in place,
  shown unavailable with a hint, so the menu no longer changes shape between screens.
- Overview: a tile view (status pill, key numbers, 1-hour trend, instances, last deploy; down and
  warning tiles tinted) next to the table, the default when 12 or fewer applications are shown;
  status summary pills, a running batches panel and a recent events strip (deploys, restarts,
  configuration changes, alert transitions).
- Application dashboard: a header with status and its reason, instances, version and last deploy;
  the six key numbers in one card; a live XLog panel and an active transactions panel (per-instance
  bars, longest running requests) under them. Instance tiles show their state with a tint instead
  of a coloured side band.
- Service detail is a hub: location trail, status pills, four key-signal cards with deploy markers,
  where the time went (SQL, external, rest), version comparison, a latency histogram with p50 and
  p95, tabs for SQL, external calls, error groups, instances and representative transactions, and
  the service's dependencies.
- Transaction detail: a header card (status, service, open trace as the one primary action, open
  logs, copy link, more), a row of seven facts, a time composition bar (SQL, external, connection
  wait, code), type badges, folded repeats with an N+1 mark, a critical path highlight, and the
  selected step in the side panel. Unavailable actions are disabled with their reason as a tooltip
  instead of sentences between the buttons.
- SQL statistics: a "Running now" card groups the requests currently executing SQL, with a
  "possible lock wait" mark when the same statement runs 3 or more times at once for 3 seconds or
  longer (database-internal locks are database monitoring and not shown).
- Web UI visual refresh: the brand block and the side menu form one dark navigation column with
  the Argos mark, screens sit on a light canvas with charts, tables and panels as white cards,
  screen titles share one size, and dashboard tile values are larger. Every side menu item has an
  icon, so the collapsed menu is an icon rail with the screen name in the tooltip; the collapse
  toggle is pinned to the bottom of the menu. The menu's scrollbar is thin and its width is
  reserved, as is the page scrollbar's, so moving between screens no longer shifts the menu, the
  top bar or the content sideways.
- Sign-in page: centred card with the product mark, a show/hide control for the password and a
  Caps Lock notice.
- Administration screens: row actions stay visible in a column pinned to the right of the table,
  filters sit in one bar, the privacy forms use an even grid, and the audit log target fits one
  line. A disabled primary button now reads as unavailable (neutral grey) everywhere.
- Agent configuration key `instrumentation.exclude-classes` now shows `N` in its "Remote" column
  (it was `Y`). Behaviour is unchanged: the key was never in the default `remote-config.allow`; a
  collector may change it only when the local list names it, and the running agent answers such a
  change with `restart_required`. The "Remote" column `Y` now means exactly "in the default list".
- Alert windows use far less heap: a one-second slot keeps its non-empty latency buckets as packed
  numbers instead of an HdrHistogram object each, with the same percentiles. Measured for one
  application at 1/30 of 5,000 transactions per second over 500 services and a full 15-minute
  window: 11.3 MiB instead of 119.9 MiB, about 340 MiB instead of 3.5 GiB for 30 applications with
  500 services each.
- Privacy deletion requests carry the user id or client address in the JSON body of
  `POST /api/v1/admin/privacy/deletions`. The query-string form
  `DELETE /api/v1/admin/privacy/subjects?user_id=|ip=...` is removed (404), so the value no longer
  reaches the access logs of the server or of a proxy. The admin privacy screen uses the new
  request.
- Agent: the default `remote-config.allow` names the keys a collector may change safely while the
  agent runs: `sampling.**`, `instrumentation.disabled`, `instrumentation.ignore-*`, `log.level`,
  `enabled`, `transaction.slow-stack.*`, `capture.error-message-max-length`, `capture.stack-depth`,
  `instrumentation.app-packages`, `async.step`, `active.snapshot-interval-seconds`,
  `metrics.interval-seconds` and `transaction.max-duration-ms`. Keys that widen what is collected
  still need the local list. Write a local list to keep the earlier five patterns.
- Agent: the context stores (task, connection and request state attached to application objects)
  share one bound of 100,000 entries, about 7 MiB, besides the 100,000 entries per store; an entry
  over it is dropped and counted.
- Error groups: the fingerprint now includes the top application frame the agent sends, so the
  groups of an error recorded by an older agent split once after the agent upgrade, and again when
  `instrumentation.app-packages` changes. A redeploy that only moves lines keeps its groups.
- Agent `STACK` steps carry line numbers (`class.method(file:line)`).
- `ARGOS_HTTP_BIND` and `ARGOS_GRPC_BIND` are host-side publish addresses of the Compose
  installation and no longer server settings: the server listens on every interface unless
  `server.address` or `argos.collector.bind` sets another address.
- Docker Compose installation: `argos-env-init.sh` budgets the container limits (server +
  PostgreSQL + ClickHouse at most 0.9 x RAM, ClickHouse `max_server_memory_usage` = 0.9 x its
  container), uses a minimum-spec tier with a warning on 8 GB hosts (7168 to 7964 MiB visible to
  Docker: ClickHouse down to 2.5 GiB, then the heap down to 1.5 GiB), refuses hosts below 7168 MiB,
  and warns when a plain-HTTP public URL on a host other than localhost will make signing in fail;
  the sign-in page and the last setup step then say that the browser did not keep the session
  cookie; the server knows the audit event `TOKEN_ISSUED`.
- Agent service names: the Spring MVC handler pattern is read on the REQUEST dispatch only and keeps
  the request's method; a handler method without a pattern gives `Controller#method`, the Servlet 4
  `HttpServletMapping` pattern names requests without a Spring handler, and otherwise the path is
  normalized (numbers, UUIDs and hex strings of 32 or more characters become `{*}`; query strings and
  fragments are dropped). Web applications with a context path prefix their names with it.
- Agent transaction ids: the node part starts from a provisional value at premain and is replaced by
  12 bits of `SecureRandom` on an agent thread (later by the server-assigned instance id); above
  2,048 ids in one millisecond the generator waits for the next millisecond, so `tx_id >> 23` is
  always the creation time. Dictionary ids and `sql_id` are XXH3-64 (own implementation without
  `sun.misc.Unsafe`) instead of FNV-1a.
- Agent start: a start that fails before a log file exists prints the single line
  `argos: agent disabled: <reason>` on stderr and nothing else; the ignore matcher skips agent class
  loaders and ignored class names independently (it required both before), and fewer classes are
  loaded on the premain thread.
- ClickHouse storage aligned with the storage decisions of ADR-0007 (the unreleased V001 is changed in
  place): transaction rollups store `quantilesDD(0.01, 0.5, 0.95, 0.99)` percentile states, read with
  `quantilesDDMerge` and rebuilt byte for byte; the server default compression is ZSTD(1) and the column
  codecs end in ZSTD(1); the `xlog` bloom filter parameters are literals (fpp 0.01, granularity 4,
  user id index granularity 1); the column names follow the protocol (`dbc_wait_ms`, `timed_out`,
  `app_version_id`, `sum_dbc_wait_ms`); the batch writer account may insert into the five raw tables
  only and the migration account reads `system.mutations`; `background_schedule_pool_size` keeps the
  ClickHouse default. Schema templates accept only `{db}`, `{p}`, `{where}`, `{retention.*}` and
  `{rollup:<table>}`, and the schema checksum is taken after the rollup expansion. The storage test
  tools rebuild rollups through a staging table and `REPLACE PARTITION`, use deduplication tokens of the
  form `<wal_instance_id>:<epoch>:<first>-<last>`, and pin the Testcontainers resource reaper image by
  digest.
- The agent test harness's `FakeCollector` speaks `argos.v1` from `proto/` instead of the
  proof-of-concept protocol and records sessions, heartbeats, clock estimates, `AgentBye` and
  deduplicated batches; new faults cover WAL-full drops, paused session reads and hello rejections in
  the protocol's check order.
- The development-only test exporter `noop` now encodes like the transport (protobuf) before it drops.
- The agent log queue is capped at 1 MiB of pending text; lines beyond it are dropped and counted in
  `argos_agent_log_dropped_total`.
- Known agent limitations in `docs/agent-config.md` now include the transport: Java 8 before 8u252,
  the JDK's own `socket_<n>` temporary file on Windows with JDK 16 or later, the warnings of plaintext
  and skipped verification, the reaction to a refused session and the meaning of
  `direct_memory_bytes`.
- Query API and OpenAPI document: unsigned 64-bit keys (transaction ids, dictionary and error group
  keys) are declared as decimal strings with the pattern `^[0-9]{1,20}$` and linted, request schemas
  mark the fields the server always requires, instance comparison outliers are judged against the
  other instances (from 3 instances on), and the enforced query API bench also requires each cold
  call within twice its target.
- Web UI delivery: the server gzips the UI's HTML, CSS, JavaScript and SVG of 2 KB or more (API JSON
  stays uncompressed) and lets browsers cache the hashed `/assets/` files for a year, while the page
  and the API stay `no-store`; the OpenAPI document lists the values of `ip_mode`, `roles`,
  `permissions` and the CSV `format` parameter and marks user names as untrusted; input and select
  borders now have 3:1 contrast; a table column with a `filterValue` key offers no include/exclude
  for a row without a key; and every end-to-end test fails on any browser CSP violation, also in
  another tab or before a navigation.
- The XLog canvas proof of concept (`/xlog-poc`) and its synthetic data generator are no longer part
  of the production build: `pnpm -C ui perf` and the `preview` end-to-end project build them with
  `vite build --mode perf` into `build/perf-dist`. `XLOG_PERF_TARGET=route` runs the frame-time
  spec against the XLog screen of the end-to-end stack and also measures the selection query and
  the time from the pointer release to the painted summary and first list row (including the GPU
  frame). Its realtime scenario plays the WebSocket protocol stub (100,000 points, then 500 points/s),
  and `XLOG_PERF_ROUTE_UNSAMPLED=1` measures an unsampled window of about 100,000 points. The bundle
  report fails when a production chunk holds a module of the proof of concept.
- UI translations load per screen: the `common`, `shell` and `auth` catalogs stay in the entry
  bundle, the `xlog`, `tx`, `trace` and `dashboard` catalogs load as same-origin chunks together with
  their route (`ui/src/i18n/routeNamespaces.ts`), and switching the language loads the new language
  first. The CSV export helper loads on the first export. The initial bundle path shrinks from
  372.3 to 359.1 KiB gzip.
- `GET /overview`, `GET /apps` and `GET /apps/{appId}` take the application state from the instance
  states: the worst state of its instances that are not archived (DOWN, then STALE, WARN, UP; DOWN
  without instances), and `instances.up` / `instances_up` count the instances that are UP or WARN,
  instead of counting live agent sessions.
- `argos-compose.sh token create` runs `argos-admin token create` inside the healthy server
  container instead of writing PostgreSQL directly: the server's token service creates the token,
  keeps the limit of 5 active tokens and writes the audit row. Without `--expires-days` the token
  now expires after 365 days (previously never).
- `argos.retention.stat-days` and `argos.retention.metric-days` may differ.
- An application's registration policy is optional: when it is not set, agents' automatic
  registration follows `argos.agent.auto-register.<env>`; applications created without a policy
  and existing applications with `approval` inherit the environment default, and the API returns
  `registration_policy_inherited`.
- User id search on applications with hashed user ids no longer answers 422.
- Instance down alerts are resolved as `target_gone` when the instance is archived or deleted.
- `instrumentation.custom-methods` items no longer take a step type: an item is
  `<class glob>#<method glob>[|<as-transaction>]` (yml: `pattern` and `as-transaction`) and always
  records a `METHOD` step. An item in the earlier format with a step type (`|SQL`, `|METHOD|true`,
  `step-type:` in the yml) is ignored with one warning while the other items apply; a pushed value
  with such an item is rejected as a whole (`FORBIDDEN_PATTERN`, `step_type_suffix`).
- Service statistics give batch transactions no Apdex: a service with only `BATCH` transactions
  has `apdex` null in `GET /api/v1/apps/{appId}/services/stats` (shown as "—"), and a service's
  Apdex counts only its non-batch transactions with `kind=ALL`.
- `CUSTOM_METHOD_CHANGED` is audited when a remote change of the custom methods is answered:
  `success` by the applying user when an agent applied it, `rejected` when every agent or the
  server refused it, with the per-instance outcome.
- The agent configuration guide explains that Log4j 2's default thread context maps get no
  correlation keys and how to turn on the garbage-free map
  (`-Dlog4j2.garbagefree.threadContextMap=true`).
- `java -jar argos-agent.jar --check` no longer registers a `<instance>-check` instance on a current
  server: its Hello is check-only and the hello row says "check-only (no instance registered)". An
  older server still registers it, and the check then ends that session with `AgentBye` as before.
- Project files: `CONTRIBUTING.md` covers building, coding conventions, the definition-of-done
  checklist, pull requests, adding an instrumentation module, dependencies and borrowed code, the
  AI-assisted contribution policy and core paths; `SECURITY.md` has the full reporting and security
  release process with GitHub private vulnerability reporting as the channel; `RELEASING.md`
  describes the real 0.x release workflow, key management and the maintainer-only steps;
  `GOVERNANCE.md` lists how repository settings are applied; `ROADMAP.md` shows the phases, gates
  and milestones; `CODE_OF_CONDUCT.md` names the reporting path; issue and pull request templates
  ask for the install method, diagnostics and AI use.
- `docs/dev-setup.md` adds the demo profile, a sample application with the agent, UI development,
  working-tree locks, Windows notes and an overview of the test suites.
- `CODEOWNERS` and the `needs-matrix` label cover the real security, secrets, command and WAL
  packages of the server, and `CODEOWNERS` also covers the release supply chain (`keys/`,
  `scripts/`, release verification).
- The servlet instrumentation also ends a streaming response at its first flush on Jetty 9.4,
  Jetty 12 (ee10, ee11) and Undertow, not only on Tomcat (matched by class name like Tomcat's).
  The module READMEs keep these containers as not yet verified until the matrix rows pass on the
  matrix runner.
- The Apache HttpClient 4 instrumentation is tested at its lower bound too (httpclient 4.5 with
  httpcore 4.4.1, part of `check`).
- `./gradlew traceabilityReport` reads Vitest, Playwright (per-test requirement annotations), shell
  script and compatibility matrix results besides JUnit, shows a per-source table, and with
  `-Ptraceability.results=none` reads no result files. The Playwright JSON report moved to
  `ui/test-results/e2e-json/results-<projects>[-shard-i-of-n].json` so that a later run no longer
  deletes it.

### Removed

- Agent proof-of-concept configuration keys `exporter` and `exporter.file.*`: they are now unknown
  keys. Test exporters are chosen with the development-only key `argos.test.exporter` (`file:<dir>`,
  `noop`, `drop`), which release builds ignore.

### Fixed

- The Java agent installer (`deploy/agent/install.sh`) installed the same jar again into a second
  version directory when run twice on a host without `cmp` (Rocky Linux 9 minimal has no
  diffutils): it now compares the SHA-256 of both files when `cmp` is missing.
- Metric queries over a short range (minutes) could miss series that were alive, for up to an hour
  after a server restart and for some new series: the host page then showed the agent health as not
  reporting and blank HTTP check values, and short-window alert rules could miss those series. The
  server stored when a series was last seen only after an hourly check, so the stored time lagged by
  up to two hours while queries allow 65 minutes; it now checks every minute (lag at most 1 hour 1
  minute) and retries a failed write at the next check.
- A Java stack trace in a host log file (`--log`) arrived as two log entries: the line before the
  exception and the exception with its frames. The host agent now joins a line to the entry before
  it when it starts with white space, `Caused by:` or `Wrapped by:`, or is an exception header such
  as `java.lang.IllegalStateException: ...`, so logback, log4j2, Spring Boot and uncaught-exception
  traces are one entry, and a trace at the end of a file is sent after 5 seconds. Normal lines,
  nginx logs and the journal are still one entry a line. Hosts get the change with
  `install.sh --upgrade` or a reinstall. The server also gives a class to bare
  `java.lang.Exception`, `java.lang.Error` and `java.lang.Throwable` headers.
- A new HTTP check showed "Since: More than 12 hours" on the host page. `since` is now the minute of
  the last change, or the check's first value when the state never changed; only a check with
  values from the start of the 12-hour window that never changed reports the window start.
- The host agent card showed the log queue as raw byte counts (`966367642 / 1073741824`); it now
  shows bytes as sizes (`922MiB / 1GiB`), and the metrics queue stays a count of requests.
- The host agent guide now shows how to send a DogStatsD metric from a shell (bash `/dev/udp`, or
  netcat with `-w1`: nmap-ncat on RHEL and Rocky Linux refuses `-w0`), and says that a tag whose
  key Argos sets on the host itself, such as `env`, is kept as `tag_<key>`.
- Development: `node e2e/stack/cli.ts restart-server` keeps the stack's management and gRPC host
  ports, so Java agents connected to the stack reconnect after a server restart.
- The host agent configuration generator printed `--ec2 auto` in the install command when EC2
  detection was turned off; it now prints `--ec2 off`, `--ec2 on` when it was turned on, and
  `--ec2 auto` only when no choice was made (ADR-0011 C-345 (1)).
- Host, nginx, HTTP check and other collected charts no longer show a dashed line at short ranges.
  The automatic step of a metric query was 10 seconds even for series collected every 15 or 30
  seconds, so every second or third bucket was empty. The step is now never finer than the
  interval the series are actually collected at (measured from the stored points): host agent
  series get 30-second buckets over the last hour. An explicit step is kept, and real gaps still
  break the line (ADR-0011 C-345 (2)).
- The State cell of a Kafka consumer group on the cluster page overflowed its row when the group
  was stalled or had lag without members. The state now stays on one line and the problem has its
  own Progress column (Stalled, Lag without members, Consuming) (ADR-0011 C-345 (3)).
- An instance that died without saying goodbye hatched the XLog, the dashboard and the reports
  with a collection outage that never ended. The outage now ends when the instance turns DOWN, is
  archived or is deleted; a restarted application (a new agent process) does not extend it. When
  the same agent process comes back after DOWN (a network partition, a paused VM), the outage
  still runs to its reconnection (ADR-0011 C-345 (4)).
- The topology map kept drawing the LLDP and CDP neighbours that a network device reported before
  its collection was turned off. A disabled device stays on the map, but its old neighbour links
  and unmanaged neighbours are no longer drawn (ADR-0011 C-345 (5)).
- The host filter of All logs (`host_entity_id` on `/api/v1/logs/*`, the host page's "View logs")
  showed only the lines the host agent collected. It now also shows the Java log lines of the
  instances running on that host, for users who can see their application (ADR-0011 C-345 (6)).
- A team member who is not allowed to see every application saw the team's incidents without an
  application (a host, a Kafka cluster) but got 404 on their alerts. The alerts of such an incident
  now appear in the active alerts, the alert history and the evidence of that member, and an
  operator of the team can acknowledge them; viewers open them but cannot acknowledge (ADR-0011
  C-339 (8)). Other alerts of no application stay with users who see every application.
- Alert titles of alerts without an application (hosts, Kafka clusters, databases, network
  devices) ended in `- server` and read like a problem of the Argos server. Mail subjects, Slack,
  Teams, Telegram, webhook and SNMP titles now name the target instead, for example
  `[CRITICAL] FIRING: Kafka cluster unreachable - orders-kafka` (up to three targets, then
  "and N more"); Argos self alerts still say `server` (ADR-0011 C-341 (3)).
- While a registered Kafka cluster does not answer, its detail no longer shows the brokers of the
  last snapshot as up: `brokers[].up` and `brokers_up` are null (unknown), `last_seen` keeps when
  each broker was last in the metadata, and the cluster page shows the brokers as unknown
  (ADR-0011 C-341 (4)).
- Network device and interface availability over 7 and 30 days was always empty: the query passed
  the window as its step, which the metric store does not support. It now uses the automatic step,
  and a failing availability query logs one WARN a minute.
- A working-tree lock (`test/lock/argos-lock.sh`, `ui/e2e/stack/lock.ts`) whose holder died between
  writing its temporary owner file and renaming it blocked every waiter until the wait ran out. Such
  a lock is now judged by that file: stale when its PID is dead.
- Heap dumps could not be stored by a server running from the container image: the default
  directory `data/artifacts` resolved against the read-only working directory `/opt/argos`, so the
  server logged "The heap dump directory could not be prepared" at start and refused uploads. The
  image now sets `ARGOS_ARTIFACTS_DIR=/data/artifacts` and
  `ARGOS_WRITER_DEADLETTER_DIR=/data/dead-letter`, and the Compose server configuration sets
  `argos.artifacts.dir: /data/artifacts`. Apply it to an existing Compose installation by updating
  `deploy/` and restarting the `server` service.
- The agent installer (`install.sh`, also `--status`) listed the shell that starts the
  application (a Jenkins `sh` step or a wrapper script with `-javaagent` on its command line) as a
  JVM with an unknown agent version, and printed "No such file or directory" for a process that
  ended while it was read. Only processes that hold an agent jar or map `libjvm.so` are listed now.
- ClickHouse wrote about 13 GB a day for its own diagnostic logs even without traffic, mostly
  `system.metric_log` (a wide row every second, flushed every 7.5 s and merged over and over).
  `deploy/clickhouse/config.d/argos.xml` now samples `metric_log` every 10 s in the transposed
  schema (query it with `WHERE metric = '...'`) and flushes `metric_log`,
  `asynchronous_metric_log`, `trace_log` and `error_log` once a minute: about 97% less written.
  `query_log` is unchanged. Apply it by restarting the `clickhouse` service.
- Reverse proxy of `compose.proxy.yaml`: responses larger than about 32 KiB were cut off when the
  browser read slower than the server wrote (`ERR_HTTP2_PROTOCOL_ERROR`; the instance metrics tab
  failed to load), and request bodies larger than 16 KiB failed with 500. The nginx workers could
  not write their temporary files under the root-owned `/tmp` tmpfs. The tmpfs now belongs to the
  nginx user, and responses are passed on without temporary files. Apply it with
  `./argos-compose.sh up` after updating `deploy/`; only the proxy restarts.
- Agent: the first sample of a counter that counts from before the JVM started was sent as one
  increase, so the first network bucket of an instance held everything since host boot (about
  50 GiB on a test host) and flattened the chart. `system_network_receive_bytes_total`,
  `system_network_transmit_bytes_total` and `container_cpu_throttled_seconds_total` are now
  baseline counters: their first sample (also after a series expired and came back) has delta 0,
  later samples report the difference as before. JVM and agent counters keep "first delta = value".
  The metric names and the server are unchanged.
- Web UI, instance metrics: one axis no longer mixes values more than 20 times apart. Tomcat is
  two panels, "Tomcat threads" (current and busy, the maximum as a dashed line) and "Tomcat
  connections"; a limit that would flatten the lines (8,192 connections next to a dozen, a file
  descriptor limit of 524,288, a large pool or heap maximum) is written after the label in the
  legend and the tooltip ("max 8,192") instead of drawn. The connection pool panel draws the pool
  size as its own dashed line, and the pool, Tomcat and file descriptor legends show each line's
  latest value, so lines that overlap stay readable. The network panel shows bytes per second
  (B/s, KiB/s, MiB/s) instead of the bytes of each bucket.
- Web UI, instance header: "Restarts in range" counted the instance's first start; the first start
  of an instance is no longer a restart.
- Web UI: the brand "Argos APM" disappeared on hover; chart time axes used US 12-hour labels; the
  application dashboard crashed when an instance had no name; the row menu closed by itself while
  the page scrolled; raw `<unknown:…>` keys and JDBC URLs were shown as names.
- `argos-compose.sh up` returned success while the reverse proxy of `compose.proxy.yaml` stayed in
  the state "created" (seen with Compose 5.8.1): it now checks after `docker compose up --wait` that
  every service of the compose files runs (and is healthy when it has a health check), starts a
  service left created once more, and fails with the services and their states otherwise.
- `smoke.sh` passed with `ARGOS_PROXY=true` although the proxy did not run: the port check now
  requires the proxy container to run and 443 to be published, and a new check `proxy` requests
  `/api/v1/setup/status` through HTTPS on 443.
- Transaction detail: "Slower than N% of them" multiplied the server's 0 to 100 value by 100 again
  (for example 9892%); it now shows the server's value rounded down.
- SQL, error and external call details: the per-instance table and the related transactions show
  instance names and shares instead of the dash or the numeric id.
- Transaction explorer: the HTTP status facet showed the dash instead of the status codes; the HTTP
  column no longer cuts the code.
- Custom dashboard list: the title and description share one line instead of being cut in two.
- XLog chart: the last time label of a narrow chart is no longer cut at the right edge.
- Code blocks (SQL text) no longer indent from the content's left edge.
- Service detail: the p50 and p95 labels of the latency distribution no longer overlap, the version
  and SQL tables fit their cards, and both trend charts carry a title; a single trend chart (error
  detail) takes the full width.
- Application map: the "Not instrumented" tag stays inside its node.

- Web UI: screens with a chart (XLog, dashboard and others) no longer scroll far past their
  content into an empty area; the hidden data table that screen readers use kept its full height.
- Web UI: a chart tooltip flipped to the left of the cursor stays inside its chart instead of
  covering the side menu or the next card.
- Agent: classes that another Java agent changed first (for example the OpenTelemetry Java agent,
  listed before Argos) are instrumented again. Types that the other agent defines at run time
  without a class file (its interfaces on `Runnable`, `Callable`, servlet filters or JDBC
  statements) no longer fail the transformation with `NoSuchTypeException`, which had disabled
  the executor module after 10 errors. Already loaded JDK classes that the other agent changed
  (`FutureTask`, `CompletableFuture`, `HttpURLConnection`) are retransformed with the interfaces
  of their class file, so the JVM no longer rejects the whole premain retransformation
  ("attempted to change superclass or interfaces").
- Compose and dogfooding docs: the `argos-admin` example in the server container clears
  `JAVA_TOOL_OPTIONS` (`-e JAVA_TOOL_OPTIONS=`); without it the command's JVM inherited the server
  heap `-Xms4096m` and did not start.
- Trace view: a callee whose caller started in the same millisecond as an earlier transaction of
  the trace (a caller and its first callee) is placed under its real caller with its caller step.
  The parent span id of the incoming traceparent now decides whenever the trace holds that
  transaction; the time overlap is the fallback.
- The overview's firing alerts panel draws only as many alerts as fit next to the application table
  and links the rest as "+N more" to the alert history, so the overview no longer scrolls at
  1366x768 when many alerts fire.
- The instance environment tab reads the agent's environment dump format (environment, system
  properties and JVM arguments as tables, masked values marked, cut and unavailable sections
  named) and the agent's self-diagnosis format (effective configuration as a map with sources,
  module state with the reason a module does not run, shown in the module status).
- The instance environment tab no longer opens the latest self-diagnosis result by itself: it is
  read (and audited) only when the user selects "Show latest self-diagnosis".
- The agent's environment dump no longer masks long paths that mix `/` with `-` or `_` (such as
  `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64`): a long run counts as a secret only within one
  alphabet (standard base64, URL-safe base64 or hex).
- The overview's firing alerts panel no longer truncates the rule name to its first letter, and the
  dashboard's firing alerts show value and threshold with their units.
- The acknowledged rows of the overview's firing alerts open the alert history on acknowledged
  alerts.
- Visual test baselines mask the whole alert badge of the top bar, including its count bubble.
- Every `alert` push of the realtime WebSocket carries the transition's `reason`, the same value as
  the alert history (previously only `target_gone`).
- The rule parts of `GET /api/v1/alerts/templates` carry their template's `template_key` and
  `template_version` instead of null.
- The agent counts an SQL execution over the statistics key cap once in
  `argos_agent_stats_overflow_total` (its result set fetch no longer counts it again), and counts
  statistics windows let go without a flush in the new `argos_agent_stats_windows_dropped_total`.
- In a container with a memory limit, `system_memory_used_bytes` is the working set (usage less
  inactive page cache), so page cache no longer makes a container look close to its limit.
- The `mount` label of the disk metrics replaces home directories (`/home/<name>`, `/Users/<name>`,
  `C:\Users\<name>`) with `~`, so no user name is sent.
- The alert screens no longer add the application and environment selects as a separate chunk to
  the first screen's download.
- A transaction's SQL count and SQL and connection wait times no longer lose updates when its
  async work runs SQL on several threads at once.
- The agent no longer drops a statistics window while the flush is running but late (a delayed
  flush thread under load could lose a whole window).
- A JDK `HttpClient.sendAsync` step is closed before the application's future completes on every
  JDK, also when the JDK completes the exchange's dependents in first-in order (JDK 21+).
- On Java 8 the agent's shutdown wait no longer depends on the wall clock.
- A pushed custom methods change that is refused (`retransform_limit`) no longer logs the
  "item disabled" WARN; the WARN follows only an applied change.
- The realtime `overview` status now uses the same instance basis as `GET /overview` and
  `GET /apps`: every instance that is not archived counts, an untracked one as down, and archived
  instances are left out.
- After the retention settings change (`PUT /admin/settings/retention`), the query API's raw,
  1-minute and 1-hour retention boundaries (`retention_exceeded`) follow the new values without
  a server restart.
- The `CUSTOM_METHOD_CHANGED` audit row names the administrator who applied the configuration
  change, read from the stored change, also when the agent's result arrives after the server
  forgot the pending change.
- `argos-admin token revoke` and `token rotate` now reach a running server: the server checks the
  token revocations in PostgreSQL every 2 seconds and closes the agent sessions of a revoked or
  expired token within 5 seconds, as the REST revoke does.
- `argos-env-init.sh --demo` no longer writes the local demo image names to `.env` when the Compose
  files come from a release package: the published demo images pinned by digest stay in use, and the
  summary no longer asks for a local image build. With the repository files it writes the local
  builds as before.

### Security

- AWS endpoint overrides accept only https URLs to the service's own AWS endpoint names (port
  443, no path, query or user info) and are checked again when the clients open, so signed
  requests never go to an IP address, another domain or an AWS host anyone can create (SEC-141).
  The external ID of an AWS connection is not written to audit rows.
- The host agent's log receivers now also skip `/root`, every `.ssh` directory, the agent's
  program directory and `*.pem`, `*.key`, `*.p12`, `*.jks` and `*.keystore` files, also in local
  mode, so a `--log` wildcard such as `/home/**/*.log` cannot reach them (SEC-146).
- Host agent tokens can no longer cut off Java agents or other teams (ADR-0011 C-339 (1)-(3),
  docs/27 section 3.3.9). Failed host agent logins count in their own per-address counter of the
  OTLP service: a revoked or expired host token that keeps reporting never blocks the address (one
  `AGENT_AUTH_FAILED` audit record per token and hour), and unknown tokens block only the OTLP
  service, so the Java agents behind the same address keep reporting. A host is bound to the host
  token of its first accepted report: reports of the same host through another token are refused
  as partial success (`host_bound_to_other_token`, one `HOST_AGENT_BINDING_REFUSED` audit record
  per host, token and hour), a retired host comes back only through its own token, and an
  administrator moves a host with `POST /api/v1/admin/host-agents/{entityId}/rebind`
  (`HOST_AGENT_REBOUND`). Per token: at most 60 new hosts a minute, 1,000 hosts (a full tracker no
  longer lets more through) and `argos.host-agent.points-per-second` points (20,000); per report:
  label values up to 128 characters and up to 64 filesystems, disks and network interfaces; per
  host: 500 `host_`/`nginx_` series. Host agent series use at most half of the metric store's
  series limit, so databases, network devices, AWS and Kafka keep the other half. A host reporting
  an EC2 instance id that another entity holds is no longer merged into it; it keeps its own
  entity with the tag `ec2_instance_id` and the server logs one WARN. The installation documents
  say to issue one host token per team and environment: the token is the trust boundary.
- Host tokens expire after 365 days by default (1 to 3650 days; `no_expiry: true` for a token that
  never expires), and their expiry is in `argos_agent_token_expiry_seconds` and the
  `cert_token_expiry` template like application tokens (ADR-0011 C-339 (5)).
  `deploy/host-agent/install.sh --process` prints a warning that the option gives the agent
  `CAP_SYS_PTRACE` and `CAP_DAC_READ_SEARCH`.
- Changing where an alert channel sends (the Telegram `api_base`, the URL of a templated webhook,
  the SNMP trap host or port) drops its stored secrets: the request must carry the bot token,
  the secret header values or the SNMP community and passphrases again, else `PUT
  /api/v1/alerts/channels/{id}` answers 422 with `secret_required` on the field (ADR-0011 C-339
  (4)). A stolen administrator session can no longer send stored secrets to another server. The
  channel form says when the secrets must be entered again.
- The offline bundle's `argos-install.sh` stops with exit code 1 when a file of the bundle does not
  match `SHA256SUMS`, on an installed host too (it only warned there), before it changes anything
  (ADR-0011 C-339 (6)). `.env` and `compose.override.yaml` are not covered and stay yours.
- Agent downloads are checked (ADR-0011 C-339 (7)): `GET /api/v1/about` gives `agent_download`
  (version and the SHA-256 of `/downloads/argos-agent.tar.gz` and `/downloads/argos-agent.jar`),
  the install guide of Admin > Applications puts a `sha256sum -c` line and
  `--jar-sha256 <hex>` into its commands and warns when the UI is opened over plain HTTP, and
  `deploy/agent/install.sh --jar-sha256 <hex>` refuses a jar with another SHA-256 (exit code 1,
  nothing changed). The documentation no longer shows a plain HTTP download.

- Database monitoring passwords are write-only, encrypted with the master key
  (`integration_targets.password_enc`, re-encrypted by `argos-admin secrets rekey`) and sent only
  to the destination they were entered for: changing the host, port, service, account or CA
  bundle, or weakening TLS, needs the password again (SEC-100). Connections verify TLS by default
  (an uploaded CA bundle such as the AWS RDS bundle is trusted alone), run only SQL fixed in the
  code, and need no superuser or SYSDBA privileges.

- Release builds of the agent ignore `argos.test.*` and `argos.testing.*` settings (system properties
  and `ARGOS_TEST_*` environment variables) and log one warning naming them. The check fails closed:
  only an agent jar whose `Implementation-Version` ends with `-SNAPSHOT` honours them, and a jar
  without that attribute or with an unreadable manifest counts as a release build. The agent jar
  checks (`checkManifestVersion`, `test/agent/check-shading.sh`) require the attribute and its match
  with the project version.
- Agent configuration warnings mask every `argos_...` run as `argos_****` before they cut a quoted
  value to 64 characters, so no part of a token is logged. A `capture.mask-patterns` expression that
  overflows the stack while matching masks the whole message as `<masked>`, and the transaction is
  kept.
- The server refuses to start when a database password is missing, shorter than 12 characters or on
  the list of well-known default passwords, masks passwords, tokens, credentials in URLs and every
  value of an `Authorization` header in every log line (masking an already masked line changes
  nothing), and ignores `argos.testing.*` settings in release builds.
- Server sessions and secrets: access, refresh and setup tokens are kept only as SHA-256 hashes and
  passwords only as bcrypt (cost 12) hashes. They are compared in constant time, never returned
  after issue and never logged. The single setup-token log line is the one exception. Log masking
  also covers the session cookies, the `X-Argos-CSRF` header, JWT-shaped values, the JWT signing
  key settings (`argos.jwt-key`, `ARGOS_JWT_KEY`, the previous key) and PEM private keys.
- Login failures look the same for unknown users and wrong passwords, a dummy bcrypt check included,
  and unknown names are locked out like real ones; their failure counts are kept in PostgreSQL, so
  a restart or another node does not reset them. Spring Security runs without HTTP sessions,
  form login, HTTP basic or `JSESSIONID`, and a revoked session is refused within 5 seconds at
  most.
- Every HTTP response carries `X-Content-Type-Options`, `X-Frame-Options: DENY`, `Referrer-Policy`,
  `Permissions-Policy` and the cross-origin opener and resource policies (HSTS on secure requests).
  API responses are always `Cache-Control: no-store`. CORS preflights are refused. Rate limit keys
  cannot be dodged with encoded paths or forged `X-Forwarded-For` headers (forwarded headers count
  only from a trusted proxy).
- API error bodies never carry stack traces, exception classes, SQL or file paths; 5xx bodies hold
  a fixed message and the request id only.
- The agent sends its token only in the gRPC call metadata: never in the hello, a batch, a log line
  (the `log.level: debug` frame logs of the gRPC library are not written, and `Bearer` values and
  `argos_` runs are masked in library messages), the self-diagnostics or the console. The agent sets
  only its relocated Netty properties and opens no network connection other than the configured
  collector.
- Alert channel destinations are validated when saved, updated, tested and before every delivery:
  `https` only by default, loopback, private, link-local, metadata and other reserved ranges
  (including IPv4 inside IPv6 forms) and the server's own addresses are refused unless an operator
  lists them in `argos.alert.webhook.allow-cidrs`; the connection goes to the resolved and checked
  address with certificate and host name verification, redirects are never followed and response
  bodies are never shown or stored. Channel targets, recipients and webhook signing keys are stored
  encrypted with the master key (AES-256-GCM envelopes; the previous key still decrypts) and
  returned masked. Plaintext SMTP is refused unless `argos.alert.smtp.insecure` is set,
  which logs a warning at startup.
- Agent tokens are stored only as SHA-256 hashes with a 14-character prefix, returned once with
  `Cache-Control: no-store` and never logged; the revoke reason is not written to the audit log.
  Remote command results are encrypted at rest (AES-256-GCM envelopes) and their bodies never
  logged; their identifiers are random UUIDs and other users' results answer 403. Remote
  configuration keys outside an instance's `remote-config.allow` are never pushed to it.
- The server refuses to start without a usable master key: missing, malformed, or (on POSIX)
  readable by group or others unless `argos.security.master-key.permissive` is set, which warns
  at every start; on Windows the file permission cannot be checked and the operator restricts it.
  `argos-admin secrets rekey` re-encrypts alert channel settings, webhook signing keys, command
  results and user id salts under the current or a new key and records `MASTER_KEY_ROTATED`.
- The runtime database account cannot update, delete or truncate audit rows, and audit partitions
  younger than 90 days cannot be dropped. Audit records, logs and privacy jobs never contain the
  deletion target, and the diagnostic bundle masks tokens, passwords, the master key, channel URLs
  and the metrics token.
- Exceptions to the vulnerability gate follow a written approval procedure in
  `docs/security/cve-exceptions.md` (reachability assessment, mitigation, approval by a maintainer
  other than the author, review date at most 90 days ahead), and the agent's remote command and
  remote configuration code is checked to contain no script engine, process execution, dynamic
  class loading or reflective lookup by a name that is not a constant.
- Dependabot opens grouped version updates monthly and security updates as soon as an advisory
  is published; the repository settings script enables Dependabot alerts and security updates,
  secret scanning with push protection and a read-only default workflow token. A Dependabot pull
  request regenerates its locks and verification metadata by the documented procedure before
  merge.

[Unreleased]: https://github.com/argos-apm/argos/commits/main
