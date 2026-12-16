# Install Argos APM with Docker Compose

This guide installs the Argos APM server on one Linux host with Docker Compose: the Argos server,
ClickHouse and PostgreSQL, with no default passwords and only two ports open to the network. It is
written for operators who have never seen Argos. Follow it from top to bottom; a first installation
takes about 30 minutes, not counting downloads and image builds
([time budget](#13-time-budget-and-tester-checklist)).

[한국어](compose.ko.md)

To only try Argos with sample applications and generated traffic on one machine, use the demo
profile instead ([section 14](#14-demo-profile)): no certificate, about five minutes.

Telemetry: none. Argos sends no usage statistics and does not check for updates. The server connects
only to the targets you configure: its two databases and, later, your alert channels.

## Quick install

With the installation bundle `argos-<version>.tar.gz` (the server image, `deploy/`, the agent and
`argos-install.sh`; see [section 3](#3-get-the-files-and-the-server-image) for how it is made) and
the certificate of the name users will open, for example a company wildcard certificate:

```sh
tar xzf argos-<version>.tar.gz && cd argos-<version>
sudo ./argos-install.sh --domain argos.example.com --cert fullchain.pem --key privkey.pem --tz Asia/Seoul
```

`argos-install.sh` runs the steps of sections 4, 5 and 8 in one go and stops at the first problem with
a message that says what to do:

1. checks the prerequisites ([section 2](#2-before-you-start): root, Docker Engine 24+, Compose
   v2.24+, `openssl`, `curl`) and the bundle's `SHA256SUMS`;
2. checks the certificate: it names `--domain` (a wildcard `*.example.com` covers one label), the
   key belongs to it, it has not expired (a warning under 30 days), the first certificate is not a
   CA, and the intermediate CA certificates are there (a warning when the file holds the server
   certificate only: Java agents need them; add them with `--chain <file>`). Any PEM key (PKCS#1,
   SEC1 or PKCS#8, unencrypted) is converted to PKCS#8;
3. loads the server image (`argos-server-image.tar.gz` next to the script, or `--image-tar`) and
   puts the collector packages of the host agent (`host-agent/` of the bundle) into
   `deploy/compose/downloads/host-agent/`, from where the server serves them to the
   [one-command host installation](../../deploy/host-agent/README.md#one-command-installation-recommended);
4. runs `argos-env-init.sh` with the public URL `https://<domain>` and `8080` on `127.0.0.1`, and
   sets `ARGOS_PROXY=true` and `ARGOS_TZ_DISPLAY` (`--tz`) in `.env`;
5. places the certificate for the agents' gRPC port (`tls/server.crt` with the chain,
   `tls/server.key` `0600` uid `10001`) and for the HTTPS proxy on 443 (`tls/proxy.crt`,
   `tls/proxy.key` `0600`);
6. starts the stack with `argos-compose.sh up` (every service, the proxy included, must run);
7. runs `smoke.sh` and prints the next steps: the setup URL, the command that shows the setup token,
   and the agent download and install commands.

Running it again on the installed host keeps `.env`, every secret and all data and brings the stack
up again; without options it reuses the settings of `.env`. A different certificate replaces the
files in `tls/` only with `--force` (the old files are kept as `*.bak-<time>`). For an evaluation
without a certificate use `--self-signed-tls` instead of `--cert` and `--key` (browsers warn; agents
need a copy of `tls/server.crt`). `sudo ./argos-install.sh --help` lists every option. Exit codes:
`0` installed, `1` a step failed (fix it and run the same command again), `2` usage error or missing
prerequisite (nothing changed).

A file of the bundle that no longer matches `SHA256SUMS` stops the run with exit code `1` before
anything changes, on a new host and on an installed one alike: the files are not the ones the bundle
was made with. Restore them from a fresh copy of the bundle. Keep local settings in `.env` and
`compose.override.yaml`: `SHA256SUMS` does not cover them.

The ClickHouse, PostgreSQL and nginx images are downloaded from Docker Hub at the first start; for a
host without Internet access see [section 3](#a-host-without-internet-access). Then connect the
applications: [Install the agent](agent.md) (download from the Argos server, `install.sh`, upgrades).
The rest of this guide describes the same installation step by step.

## 1. What you get

### Services, ports and volumes

| Service | Image | Networks | Host ports |
|---|---|---|---|
| `server` | `argos-server`, built from the source in this version ([section 3](#3-get-the-files-and-the-server-image)) | `front`, `back` | `8080` (UI and REST API), `9100` (agent gRPC, TLS) |
| `clickhouse` | `clickhouse/clickhouse-server` 26.8 LTS, pinned by digest | `back` | none |
| `postgres` | `postgres` 16, pinned by digest | `back` | none |

- Only `8080` and `9100` are published on the host (the optional reverse proxy of
  [section 8](#8-reverse-proxy-https-on-443) adds `443`). ClickHouse (`8123`, `9000`) and PostgreSQL
  (`5432`) are reachable only inside the `back` network.
- The `back` network is internal: the databases have no route out of the host. Only the server is
  also on `front`, which carries its published ports and its connections to the alert channels you
  configure.
- The management port `8081` (health, Prometheus metrics) is not published. You can publish it on
  `127.0.0.1` of the host only ([section 7.2](#72-management-port)).
- The server runs as uid/gid `10001`, never as root, with a read-only root file system.

| Volume | Mounted at | Content |
|---|---|---|
| `argos-data` | server `/data` | write-ahead log (`wal/`, up to 10 GiB), setup token, session signing key |
| `argos-logs` | server `/logs` | server log files (JSON Lines, 100 MB x 10) |
| `clickhouse-data` | ClickHouse data directory | monitoring data (transactions, profiles, metrics, statistics) |
| `postgres-data` | PostgreSQL data directory | configuration data: users, apps, agent tokens, audit log |

The Compose project is named `argos` (`COMPOSE_PROJECT_NAME` in `.env` changes it), so Docker shows
the volumes as `argos_argos-data` and so on.

Files on the host, in `deploy/compose/`:

| Path | Content |
|---|---|
| `.env` | settings without secrets (image, public URL, bind addresses, memory, retention), mode `0600` |
| `secrets/` | generated passwords and keys, directory `0700`, files `0600` |
| `tls/` | the gRPC certificate and key ([section 4](#4-prepare-the-grpc-certificate)) |
| `compose.override.yaml` | optional: your own Compose changes; `argos-compose.sh` adds it when it exists |

### Single node, no replication

This installation is a single node. The bundled ClickHouse keeps its tables as plain
(non-replicated) MergeTree tables on one server, and there is no failover. If the host or its disk
is lost, the monitoring data is lost. The configuration data in PostgreSQL is the part to back up
first. Converting to a replicated ClickHouse setup is not covered by this guide.

## 2. Before you start

### Host

- Linux on x86-64 (amd64). This version provides the server image for amd64 only. The reference
  systems are Ubuntu 22.04 and RHEL 9.
- Docker Engine 24 or later (rootful; rootless Docker is not supported), the Compose plugin v2.24 or
  later, `openssl` and `curl` (`smoke.sh` uses it):

  ```sh
  docker version --format '{{.Server.Version}}'
  docker compose version
  openssl version
  curl --version
  ```

  If your user is not in the `docker` group, put `sudo` in front of the two `docker` commands.

- Root access through `sudo`. The secret files belong to uid `10001`, the user of the server
  container, so the installation scripts run as root.
- Time synchronization (chrony or NTP). Agents compare their clocks with the server's.
- Docker Desktop on Windows or macOS is not a supported production setup: file modes such as `0600`
  cannot be enforced on NTFS and other non-POSIX file systems.

### CPU, memory and disk

| Resource | Evaluation | Production (one node) |
|---|---|---|
| CPU | fewer cores work at a lower load | 8 cores |
| Memory | 8 GB: evaluation only, `argos-env-init.sh` warns. An 8 GB host shows Docker about 7.5 to 7.9 GiB; from 7168 MiB on the script uses the minimum-spec tier with smaller limits ([section 7.1](#71-memory)), below 7168 MiB it refuses | 16 GB or more |
| Free disk | at least 20 GB (`argos-env-init.sh` refuses less) | 100 GB or more, sized with the table below; SSD |

`argos-env-init.sh` divides the memory of the host between the three containers
([section 7.1](#71-memory)).

Disk sizing estimates with the default retention (transactions 30 days, profiles 7 days, statistics
and metrics 14 days, 1-minute aggregates 90 days, 1-hour aggregates 365 days):

| Load | Instances | Stored after the retention period | Recommended disk |
|---|---|---|---|
| 500 transactions/s | 50 | about 140 GB | 500 GB SSD |
| 2,000 transactions/s | 150 | about 500 GB | 1 TB SSD |
| 5,000 transactions/s | 300 | about 1.2 TB | 2 TB SSD; consider more than one node (not available in this version) |

Add about 32 GB for the write-ahead log (10 GiB), the free space ClickHouse keeps (10 GiB),
PostgreSQL (10 GB) and logs (2 GB). Keep backups on another machine. Use ext4 or xfs.

### Network

| Direction | Port | From or to |
|---|---|---|
| inbound | `8080/tcp` | browsers of Argos users, or only the reverse proxy ([section 8](#8-reverse-proxy-https-on-443)) |
| inbound | `9100/tcp` | the monitored Java applications (agents) |
| inbound, optional | `443/tcp` | browsers, when you use the reverse proxy of [section 8](#8-reverse-proxy-https-on-443) |
| outbound, installation only | `443/tcp` | Docker Hub, to download the ClickHouse and PostgreSQL images |
| outbound, optional | as configured | your alert channels (mail server, webhooks) |

Nothing else is needed at run time. Telemetry: none.

## 3. Get the files and the server image

Released packages with prebuilt, digest-pinned server images are not published yet. Until then you
build the server image from the source.

When you download a release, verify it first: see [Verify a release](verify-release.md).

1. Get the source. The public repository does not exist yet: use the location or the git bundle the
   maintainers give you, then change into it:

   ```sh
   git clone https://github.com/argos-apm/argos.git
   cd argos
   ```

   On a host with a restrictive umask (`027` or `077`, as hardening guides recommend) the
   configuration files that the containers read end up unreadable for them; `argos-compose.sh up`
   then refuses to start. Run `umask 022` before the checkout, or fix the files afterwards
   ([section 11](#11-troubleshooting)).

2. Build the server image on a machine with JDK 21, Node.js 24.x (24.14.0 or later, with Corepack)
   and Docker. [docs/dev-setup.md](../dev-setup.md) section 1 lists these tools; no global Gradle or
   pnpm is needed. The user who builds must be able to use Docker (a member of the `docker` group),
   because the build loads the image into the local Docker daemon; do not run `./gradlew` with
   `sudo`. The same holds for `docker image ls`, `docker save` and `docker load` below: without the
   `docker` group, put `sudo` in front of them. From the repository root:

   ```sh
   ./gradlew :server:jibDockerBuild
   ```

   The build includes the web UI and loads the image `argos-server:<version>` (for example
   `argos-server:0.0.0-SNAPSHOT`) into the local Docker daemon. Check it:

   ```sh
   docker image ls argos-server
   ```

3. If you built the image on another machine, copy it to the Argos host:

   ```sh
   docker save argos-server:0.0.0-SNAPSHOT | gzip > argos-server.tar.gz   # on the build machine
   docker load -i argos-server.tar.gz                                     # on the Argos host
   ```

4. All further commands run in `deploy/compose/` of the source tree on the Argos host:

   ```sh
   cd deploy/compose
   ```

The ClickHouse and PostgreSQL images are referenced by tag and digest, the same as in
`deploy/clickhouse/image.properties` and `deploy/postgres/image.properties`. Docker downloads them
at the first start.

### The installation bundle

For the [quick install](#quick-install), make one archive on the build machine, after
`./gradlew :server:jibDockerBuild :agent:agent-dist:agentTarball`:

```sh
deploy/compose/offline-bundle.sh bundle
```

It writes `build/bundle/argos-<version>.tar.gz` (about 250 MB, plus the four collector packages of
the host agent, together several hundred MB) and prints its SHA-256. The archive
unpacks to `argos-<version>/` with `argos-install.sh`, `argos-server-image.tar.gz` (`docker save`,
gzip), `argos-agent-<version>.tar.gz`, `host-agent/` (the four OpenTelemetry Collector contrib
packages that `deploy/host-agent/install.sh` pins: rpm and tar.gz for amd64 and arm64), the
committed `deploy/` tree (a warning lists local changes under `deploy/` that it leaves out), a
`README` and `SHA256SUMS`, which `argos-install.sh` checks before it changes anything. Copy it to the Argos host (for example with `scp`) and compare the
archive's SHA-256 with the value the build printed (`sha256sum argos-<version>.tar.gz`) before you
unpack it: `SHA256SUMS` inside the archive only proves that the files match each other. The ClickHouse,
PostgreSQL and nginx images are not in it: the host downloads them from Docker Hub.

The build machine downloads the collector packages from the GitHub release named in
`deploy/host-agent/install.sh`, over HTTPS, and stops (exit `1`) when one does not have the pinned
SHA-256. Without Internet access on the build machine, give a directory with the four files:
`--host-agent-packages <dir>` (missing files: exit `2`). `--no-host-agent-packages` leaves them out:
hosts then download the package from GitHub during the one-command installation. `argos-install.sh`
puts the packages into `deploy/compose/downloads/host-agent/` (root, files `0644`), which
`compose.yaml` mounts read-only into the server (`ARGOS_DOWNLOADS_HOST_AGENT_DIR`); the server
serves a file there only under its pinned name with its pinned SHA-256. Without the directory the
stack starts as before (the server answers `404` for the packages). An installation made without the
bundle can copy the four files there by hand.

### A host without Internet access

`deploy/compose/offline-bundle.sh` moves everything by file instead. On the build machine (Docker,
Internet access, a git checkout, after `./gradlew :server:jibDockerBuild :agent:agent-dist:agentJar`):

```sh
deploy/compose/offline-bundle.sh save
```

It writes `build/offline-bundle/argos-offline-<version>/`: the server image, the ClickHouse,
PostgreSQL and nginx images pinned by digest (linux/amd64), `deploy.tar` (the committed `deploy/`
directory), the agent jar, the collector packages of the host agent (`host-agent/`, the same options
as `bundle`) and `SHA256SUMS`, about 650 MB without the collector packages. Copy the whole directory to the Argos
host and run there:

```sh
sudo ./offline-bundle.sh load            # unpacks into /opt/argos; --dest <dir> to change
cd /opt/argos/deploy/compose
```

`load` also puts the collector packages into `deploy/compose/downloads/host-agent/`.

`load` checks the checksums, loads the images and checks that every pinned reference resolves
without a pull. It needs Docker Engine with the containerd image store (the default of a new Docker
Engine 29 installation; `docker info -f '{{.DriverStatus}}'` shows `io.containerd.snapshotter`).
With the classic image store it stops before loading anything and prints how to switch: the pinned
digests would not survive `docker load` there. Then continue with section 4 in
`/opt/argos/deploy/compose`.

## 4. Prepare the gRPC certificate

Agents connect to port `9100` over TLS and verify the server certificate, including the host name.
The server does not start without a certificate and key, and `argos-compose.sh up` checks for them:
place them before the first start.

| File | Content | Mode and owner |
|---|---|---|
| `tls/server.crt` | the server certificate, followed by any intermediate CA certificates (PEM) | `0644` |
| `tls/server.key` | its private key, unencrypted PKCS#8 PEM (first line `BEGIN PRIVATE KEY` between dashes) | `0600`, owned by uid `10001` |

The certificate must name every address the agents use in its subject alternative names: the DNS
name (for example `argos.example.com`) and, if agents connect by IP address, that IP address.

### Option A: a certificate from your organization

Ask your certificate authority for a server certificate with the names above and copy the files:

```sh
mkdir -p tls && chmod 0700 tls
cp /path/to/argos.example.com.crt tls/server.crt
cp /path/to/argos.example.com.key tls/server.key
```

If the first line of the key is not `BEGIN PRIVATE KEY` between dashes, convert the key to PKCS#8
with the following command, for example a `BEGIN RSA PRIVATE KEY` key (PKCS#1) or a
`BEGIN EC PRIVATE KEY` key (SEC1). The command also works when an EC key starts with a
`BEGIN EC PARAMETERS` block:

```sh
openssl pkcs8 -topk8 -nocrypt -in /path/to/argos.example.com.key -out tls/server.key
```

If the first line is `BEGIN ENCRYPTED PRIVATE KEY`, decrypt the key instead; `openssl` asks for its
passphrase:

```sh
openssl pkcs8 -in /path/to/argos.example.com.key -out tls/server.key
```

Then check the first line of the result:

```sh
head -n 1 tls/server.key
```

It must print `-----BEGIN PRIVATE KEY-----`.

Agents then need the CA certificate (chain) that issued it, unless their JVM trusts that CA already.

### Option B: an evaluation certificate from your own CA

For an evaluation, create a small CA of your own and a server certificate signed by it. Set the two
variables to the name and the address that agents will use, then run the commands as they are:

```sh
CERT_DNS=argos.example.com
CERT_IP=192.0.2.10
mkdir -p tls && chmod 0700 tls
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -sha256 -days 1095 -nodes \
  -subj "/CN=Argos evaluation CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -keyout tls/ca.key -out tls/ca.crt
openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -sha256 -nodes -subj "/CN=$CERT_DNS" \
  -keyout tls/server.key -out tls/server.csr
printf 'subjectAltName=DNS:%s,IP:%s\nextendedKeyUsage=serverAuth\nkeyUsage=critical,digitalSignature\n' \
  "$CERT_DNS" "$CERT_IP" > tls/server.ext
openssl x509 -req -sha256 -days 365 -in tls/server.csr \
  -CA tls/ca.crt -CAkey tls/ca.key -CAcreateserial \
  -extfile tls/server.ext -out tls/server.crt
openssl verify -CAfile tls/ca.crt tls/server.crt
rm -f tls/server.csr tls/server.ext tls/ca.srl
```

The last `openssl verify` prints `tls/server.crt: OK`. You get:

- `tls/ca.crt`: the CA certificate. Copy it to every agent host (`server.tls.ca-file`,
  [section 9](#9-connect-the-first-agent)).
- `tls/ca.key`: the CA key. Move it off the server to a safe place; you need it only to issue the
  next server certificate. The server never reads it.
- `tls/server.crt`, `tls/server.key`: the server's certificate (valid for one year) and key.

### Option C: a self-signed certificate for a short evaluation

For a quick evaluation on a test host, `argos-env-init.sh` can write a self-signed certificate in
[step 1](#step-1-generate-the-configuration-and-the-secrets): add `--self-signed-tls` with every
name and IP address agents will use, separated by commas:

```sh
sudo ./argos-env-init.sh --public-url http://localhost:8080 --self-signed-tls argos.example.com,192.0.2.10
```

It writes `tls/server.crt` (`0644`, valid 365 days, the names as subject alternative names: `DNS:`
for a name, `IP:` for an IPv4 or IPv6 address) and `tls/server.key` (`0600`, owned by uid `10001`
on a Linux Docker Engine), and prints a warning that the certificate is for an evaluation only. It
needs `openssl` 1.1.1 or later (exit code 2 otherwise) and refuses to replace existing
`tls/server.crt` or `tls/server.key` files (exit code 2): delete them first to create new ones.
It is never done without the option.

Each agent must trust exactly this certificate: copy `tls/server.crt` to the agent host and name it
in `server.tls.ca-file` ([section 9](#9-connect-the-first-agent)). There is no CA behind it, so a
new certificate means copying the new file to every agent again. Do not use it in production: use
[Option A](#option-a-a-certificate-from-your-organization) or a CA of your own as in
[Option B](#option-b-an-evaluation-certificate-from-your-own-ca).

### Give the key to the server

With either option, set the modes and give the key to uid `10001`, the server's user:

```sh
chmod 0644 tls/server.crt
chmod 0600 tls/server.key
sudo chown 10001:10001 tls/server.key
```

### Certificates in production

Run a CA in two levels: an offline root CA (about 10 years) whose key never touches a server, and an
issuing intermediate CA (about 3 years) that signs one-year server certificates. Agents receive the
intermediate and root certificates as one PEM file in `server.tls.ca-file`. There is no revocation
checking (CRL, OCSP): if a key leaks, replace the CA and distribute the new `server.tls.ca-file` to
the agents.

Renew the server certificate before it expires. The new key must be unencrypted PKCS#8, like the
first one ([Option A](#option-a-a-certificate-from-your-organization) shows the check and the
conversion). `compose restart` does not check the files the way `argos-compose.sh up` does, so
replace them and give the key to the server again before you restart. The commands use `sudo`
because the old key belongs to uid `10001` and a replaced file can belong to root:

```sh
sudo cp /path/to/new-server.crt tls/server.crt
sudo cp /path/to/new-server.key tls/server.key
sudo chmod 0644 tls/server.crt
sudo chmod 0600 tls/server.key
sudo chown 10001:10001 tls/server.key
```

Check the files before the restart:

```sh
ls -ln tls/
openssl x509 -noout -ext subjectAltName -enddate -in tls/server.crt
```

`ls -ln` must show `server.key` as `-rw-------` with owner and group `10001 10001`, and
`server.crt` as `-rw-r--r--`. `openssl x509` prints the names of the new certificate and its new
expiry date (`notAfter`). Then restart the server and check that it is healthy again (this can take
a minute) and that the last `gRPC collector` line of its log says `(TLS 1.2+, JDK provider)`:

```sh
sudo ./argos-compose.sh compose restart server
sudo ./argos-compose.sh status
sudo ./argos-compose.sh logs --no-color server | grep "gRPC collector" | tail -n 1
```

If the server does not start, its log names the certificate or key file and the problem
([Troubleshooting](#11-troubleshooting)).

Do not turn certificate checks off on the agents (`server.tls.insecure-skip-verify`), and do not run
the collector in plaintext: agent tokens and all collected data would cross the network readable.

## 5. Install step by step

### Choose the address of the UI

The session cookies of the UI are `Secure`: a browser sends them over plain HTTP only to
`localhost`. Signing in over `http://<host>:8080` from another computer therefore does not work.
Decide now how users will open the UI; that address is the **public URL** you give in step 1:

| Where the browser runs | Address in the browser and public URL |
|---|---|
| on the Argos host itself | `http://localhost:8080` |
| on your workstation, through an SSH tunnel: `ssh -N -L 8080:127.0.0.1:8080 <user>@<host>` | `http://localhost:8080` |
| anywhere, through the HTTPS reverse proxy ([section 8](#8-reverse-proxy-https-on-443)) | `https://argos.example.com` |

The public URL must be exactly the address in the browser's address bar (scheme, host and port): the
server refuses changing requests and WebSockets from any other origin, and uses the URL in links.

`ARGOS_SECURITY_COOKIE_SECURE=false` in `.env` makes the server send the session cookies over plain
HTTP to any host. It is meant only for a short evaluation on a trusted network: the session cookies
then cross the network readable, and the server logs a warning at every start.

### Step 1: Generate the configuration and the secrets

```sh
sudo ./argos-env-init.sh --public-url http://localhost:8080
```

Use your public URL from the table above. Without `--public-url` the script uses
`http://<host name>:8080`, which works in a browser only together with
`ARGOS_SECURITY_COOKIE_SECURE=false`.

When the public URL is plain `http://` and its host is not `localhost`, `127.0.0.1` or `[::1]`, the
script prints a warning that signing in from other computers will fail, with the choices of the
table above and `ARGOS_SECURITY_COOKIE_SECURE=false`. It is a warning, not an error: the exit code
stays 0. Change `ARGOS_WEB_PUBLIC_URL` (or the other settings it names) in `.env` and run
`sudo ./argos-compose.sh up` again. If you sign in at such an address anyway, the sign-in page says
that the browser did not keep the session cookie.

The script:

1. checks the prerequisites (Docker 24+, Compose v2.24+, `openssl`, at least 20 GB of free disk,
   at least 7168 MiB of memory visible to Docker, the 8 GB minimum ([section 7.1](#71-memory)),
   root on a Linux Docker Engine) and stops with exit code 2 and a list of what is missing;
2. computes the container memory limits and the server heap from the memory Docker reports
   ([section 7.1](#71-memory));
3. creates `secrets/` (mode `0700`) with one file per password or key (mode `0600`, owned by uid
   `10001`), each from a cryptographically secure random generator: the PostgreSQL accounts, the three
   ClickHouse accounts, the master key and the metrics token;
4. writes `secrets/clickhouse.env` (`0600`) with the SHA-256 hashes of the ClickHouse passwords, which
   ClickHouse reads instead of the passwords;
5. writes `.env` (`0600`) with settings only, no secret;
6. refuses, before it hashes anything, any secret that is empty, shorter than 12 characters or one of
   `changeme`, `password`, `argos`, `admin`, `postgres`, `clickhouse`, `123456`, `qwerty`, `default`
   (exit code 3; this matters for files you placed in `secrets/` yourself);
7. prints the memory plan, the next commands and, when it applies, the public URL warning above.

It keeps existing files; `--force` replaces `.env` and every secret (see the warning in
[section 10](#10-stop-restart-and-uninstall)). It prints no secret. `--help` lists all options.

Back up `secrets/` (above all `secrets/master_key`) and `tls/` now, to a place outside this host.
Without them the data volumes cannot be used again.

### Step 2: Start the stack

```sh
sudo ./argos-compose.sh up
```

`up` checks `.env`, `secrets/` and `tls/` (presence, modes and owners) and that the server image
exists, then starts PostgreSQL and ClickHouse, waits until both are healthy, starts the server and
waits until it is healthy (at most 600 seconds; `--timeout` changes that). At the first start the
server creates the database schemas, which takes up to a minute. If it fails, see
[Troubleshooting](#11-troubleshooting).

### Step 3: Check the health

```sh
sudo ./argos-compose.sh status
```

All three services show `healthy`. The server's health check calls
`http://127.0.0.1:8081/actuator/health` inside its container. The server log:

```sh
sudo ./argos-compose.sh logs server
```

### Step 4: Run the smoke test

```sh
sudo ./smoke.sh
```

`smoke.sh` checks the installed state and changes nothing; the setup wizard stays open for you. It
checks that:

- `.env` holds no secret and is `0600`, `secrets/` is `0700`, its files are `0600` and none is empty,
  short or a default password;
- the published ports are exactly `8080` and `9100` (plus `127.0.0.1:8081` when you publish the
  management port, and `443` with the reverse proxy), and no database port is published;
- ClickHouse and PostgreSQL run the images pinned in `image.properties`;
- the `back` network is internal and the databases are attached to it only;
- the server runs as uid `10001` and can write `/data`, and all three services are healthy;
- `/actuator/*` answers `404` on port `8080`;
- the setup wizard refuses requests without the setup token or with a wrong one (`403`), or, after
  the setup, answers `404`.

It ends with `smoke: passed` and exit code 0, or stops at the first violation with `smoke: FAIL` and
exit code 1. Lines `NOT VERIFIABLE` name checks this host cannot make (for example file modes on a
file system without POSIX modes).

### Step 5: Create the first administrator

After the first start the server has no user. It issues a one-time **setup token** that protects the
setup wizard:

- It is written to the file `setup-token` in the server's data directory, which is
  `/data/setup-token` in the `argos-data` volume (mode `0600`, uid `10001`), and to one line of the
  server log. The file always holds the current token; read it there:

  ```sh
  sudo ./argos-compose.sh compose exec server cat /data/setup-token
  ```

  Or take the last such line of the server log (container logs keep the lines of earlier starts):

  ```sh
  sudo ./argos-compose.sh logs --no-color server | grep "Setup token" | tail -n 1
  ```

  The line is JSON. The token is the value after the colon at the end of `message`, up to the
  closing quote (shortened, token masked):

  ```text
  server-1  | {"ts":"2026-11-15T09:00:12.345Z","level":"WARN","logger":"io.argos.server.auth.setup.SetupTokenBootstrap",...,"message":"Setup token (one use, valid for 30 minutes until 2026-11-15T09:30:12.341Z; same value in /data/setup-token): XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX"}
  ```

- It is valid for 30 minutes after the server start and for one use. When it has expired, restart
  the server for a new one. A restart makes the previous token invalid: read the new one from the
  file again.

  ```sh
  sudo ./argos-compose.sh compose restart server
  ```

Open the setup wizard at `<public URL>/setup` and go through its steps:

1. **Setup token**: paste the token.
2. **Administrator**: user name (1 to 64 characters: letters, digits and `. _ @ + -`) and password,
   entered twice (12 to 128 characters; common passwords, the user name and the word "argos" are
   refused).
3. **IP addresses**: choose how Argos stores the client IP addresses of monitored requests. The choice
   is required; **Masked (recommended)** is preselected and keeps only the network part
   (`203.0.113.0`). **Full address** needs a legal basis for processing personal data; **Not
   collected** stores none.
4. **Finish**: the administrator is created and signed in. The screen says how to connect the first
   application: create an agent token with the `token create` command of `argos-compose.sh` and
   start the application with the agent ([section 9](#9-connect-the-first-agent)). The application
   is listed in the application selector at the top of the UI as soon as its token exists;
   [section 9](#check-the-connection) shows how to check that its agent is connected.

The token is then invalid and its file is deleted. From now on the wizard is closed: the setup API
answers `404` and `/setup` shows "Setup is already complete".

In this version, if the password of the only administrator is lost, the only way back is to
uninstall with `down --volumes` and install again, which deletes all data
([section 10](#10-stop-restart-and-uninstall)). Keep the password in a safe place.

## 6. Unattended installation

For scripted installations, create the administrator without the wizard. The IP collection mode is
required:

```sh
sudo ./argos-env-init.sh --public-url https://argos.example.com --unattended --ip-mode masked
```

| `--ip-mode` | Meaning |
|---|---|
| `masked` | keep the network part only (recommended) |
| `full` | keep the full address (needs a legal basis) |
| `off` | do not store client addresses |

With `--unattended` the script also generates `secrets/admin_password` (24 random characters) and
writes `ARGOS_UNATTENDED=true`, `ARGOS_IP_MODE` and `ARGOS_ADMIN_USERNAME` (default `admin`, or
`--admin-user`) into `.env`. Then start as usual (`sudo ./argos-compose.sh up`, `sudo ./smoke.sh`).
Right after the installation, before anyone changes the password, `sudo ./smoke.sh --check-admin-login`
also signs in with `secrets/admin_password`, checks that the password must be changed and signs out
again; after the password change it fails.

The server creates the administrator at the first start; no setup token is issued and the wizard
answers `404`. Sign in with that user name and the password from `secrets/admin_password`:

```sh
sudo cat secrets/admin_password
```

The UI asks you to choose a new password first. After that the file no longer grants access, and the
server does not read it again once an administrator exists.

The server refuses to start, with a message naming the problem, when the password file is missing or
unreadable, when its password violates the password policy, or when `ARGOS_IP_MODE` is not set. It
logs a warning when the group or others can read the password file.

In this version, if the password of the only administrator is lost, the only way back is to
uninstall with `down --volumes` and install again, which deletes all data
([section 10](#10-stop-restart-and-uninstall)). Keep the new password in a safe place.

## 7. Configuration

`argos-env-init.sh` writes `.env`; `.env.example` lists every variable with a one-line description.
To change a setting, edit `.env` (as root) and run `sudo ./argos-compose.sh up` again. Do not use
`argos-env-init.sh --force` for this: it also replaces the secrets.

### 7.1 Memory

| Variable | Meaning |
|---|---|
| `ARGOS_SERVER_MEM` | memory limit of the server container |
| `ARGOS_SERVER_JAVA_OPTS` | heap of the server JVM (`-Xms`, `-Xmx`); the image adds the other JVM options |
| `ARGOS_CH_MEM` | memory limit of the ClickHouse container |
| `ARGOS_CH_MAX_SERVER_MEMORY_USAGE` | ClickHouse's own memory limit in bytes (`max_server_memory_usage`) |
| `ARGOS_CH_WRITER_MAX_MEMORY_USAGE`, `ARGOS_CH_READER_MAX_MEMORY_USAGE` | memory limit of one insert and of one query in bytes |
| `ARGOS_PG_MEM` | memory limit of the PostgreSQL container |
| `ARGOS_PG_SHARED_BUFFERS`, `ARGOS_PG_EFFECTIVE_CACHE_SIZE` | PostgreSQL `shared_buffers` and `effective_cache_size` |

The script computes them from the memory Docker reports (`--ram-mb` overrides it). The budget counts
container limits:

| Item | Rule | Lower bound | Upper bound |
|---|---|---|---|
| server heap | 0.25 x RAM | 2 GiB | 16 GiB |
| server container | heap + 1 GiB | | |
| PostgreSQL `shared_buffers` | 0.03 x RAM | 256 MB | 4 GB |
| PostgreSQL container | 3 x `shared_buffers` | 1 GiB | |
| ClickHouse container | 0.47 x RAM / 0.9 (about 0.52 x RAM) | 3 GiB | 72818 MiB |
| ClickHouse limit (`max_server_memory_usage`) | 0.9 x ClickHouse container | | |
| server container + PostgreSQL container + ClickHouse container | at most 0.9 x RAM; the ClickHouse container gives way first, down to 3 GiB | | |
| minimum-spec tier (7168 to 7964 MiB visible to Docker) | the ClickHouse container goes down to 2.5 GiB, then the server heap down to 1.5 GiB | ClickHouse 2.5 GiB, heap 1.5 GiB | |
| one insert / one query | 4/15 / 2/5 of the ClickHouse limit | | |

From 7965 MiB of memory visible to Docker on, these rules always fit (server 3072 + PostgreSQL
1024 + ClickHouse 3072 MiB = 7168 MiB, at most 0.9 x RAM). An 8 GB host shows Docker less, about
7.5 to 7.9 GiB. Between 7168 and 7964 MiB the script uses the **minimum-spec tier** and prints a
warning: the ClickHouse container may go down to 2.5 GiB (its limit stays 0.9 x the container), and
only when that is not enough the server heap goes down to 1.5 GiB (the server container stays
heap + 1 GiB). Use such a host for an evaluation or a small load only, and add memory before a
heavier load. Below 7168 MiB the script stops with exit code 2.

Results (MiB) for five memory sizes:

| RAM | server container / heap | ClickHouse container / limit | PostgreSQL container / `shared_buffers` | containers together / budget |
|---|---|---|---|---|
| 7168, the minimum (tier) | 2867 / 1843 | 2560 / 2304 | 1024 / 256 | 6451 / 6451 |
| 7680, a typical 8 GB host (tier) | 3072 / 2048 | 2816 / 2534 | 1024 / 256 | 6912 / 6912 |
| 8 GiB (8192) | 3072 / 2048 | 3276 / 2948 | 1024 / 256 | 7372 / 7372 |
| 16 GiB (16384) | 5120 / 4096 | 8152 / 7336 | 1473 / 491 | 14745 / 14745 |
| 32 GiB (32768) | 9216 / 8192 | 17112 / 15400 | 2949 / 983 | 29277 / 29491 |

A "16 GB" host shows somewhat less memory to Docker, so its values come out a little lower; the
script prints its plan. ClickHouse's own limit is 0.9 x its container limit, so ClickHouse refuses a
query that is too large before the kernel kills the container. Below 16 GB the script warns that the
result is an evaluation configuration. If you change the values by hand, keep these relations.

The server heap is 4 GiB on a 16 GB host. The container leaves 1 GiB above the heap for direct memory
(512 MiB), metaspace and threads. With a 4 GiB heap keep the collector's message size limit
(`argos.collector.max-message-bytes`, default 4 MiB) at 16 MiB or less.

### 7.2 Management port

The server answers health checks and Prometheus scrapes on its management port `8081`. By default
the port is not published. With

```sh
ARGOS_MGMT_EXPOSE=true
```

in `.env`, `sudo ./argos-compose.sh up` publishes it on `127.0.0.1:8081` of the host only, for a
Prometheus or a health check on the same host. `/actuator/health` is open and shows no details.
`/actuator/prometheus` and `/actuator/info` need the bearer token in `secrets/metrics_token`
(`Authorization: Bearer ...`) and a client address inside `ARGOS_METRICS_ALLOW_CIDRS` (default:
loopback and the private Docker address ranges). `/actuator/env` does not exist.

### 7.3 Other variables

| Variable | Default | Meaning |
|---|---|---|
| `ARGOS_SERVER_IMAGE` | the local build `argos-server:0.0.0-SNAPSHOT` | server image (`--server-image`) |
| `ARGOS_WEB_PUBLIC_URL` | `http://<host name>:8080` | the address of the UI in the browser (`--public-url`, [section 5](#choose-the-address-of-the-ui)) |
| `ARGOS_HTTP_BIND` | `0.0.0.0` | host address on which `8080` is published (`--http-bind`); `127.0.0.1` behind a reverse proxy on the same host |
| `ARGOS_GRPC_BIND` | `0.0.0.0` | host address on which `9100` is published (`--grpc-bind`) |
| `ARGOS_MGMT_EXPOSE` | `false` | publish the management port on `127.0.0.1` ([section 7.2](#72-management-port)) |
| `ARGOS_SNMP_TRAPS`, `ARGOS_SNMP_TRAP_BIND`, `ARGOS_SNMP_TRAP_PORT` | `false`, `0.0.0.0`, `162` | publish the SNMP trap listener on a host UDP port ([section 18](#18-snmp-traps)) |
| `ARGOS_PROXY`, `ARGOS_PROXY_BIND` | `false`, `0.0.0.0` | start the reverse proxy of `compose.proxy.yaml`, and the host address of its port `443` ([section 8](#8-reverse-proxy-https-on-443)) |
| `ARGOS_PROXY_SUBNET`, `ARGOS_PROXY_IP` | `172.16.240.0/24`, `172.16.240.254` | subnet of the `front` network and the proxy's fixed address in it, the only address from which the server accepts `X-Forwarded-*` headers ([section 8](#8-reverse-proxy-https-on-443)) |
| `ARGOS_UNATTENDED`, `ARGOS_IP_MODE`, `ARGOS_ADMIN_USERNAME` | `false` | unattended installation ([section 6](#6-unattended-installation)) |
| `ARGOS_START_PERIOD` | `60s` | how long the server health check waits after a start before failures count |
| `ARGOS_LOG_LEVEL` | `INFO` | server log level |
| `ARGOS_TZ_DISPLAY` | `UTC` | time zone of times in alert messages (data is always stored in UTC) |
| `ARGOS_RETENTION_XLOG_DAYS`, `ARGOS_RETENTION_PROFILE_DAYS`, `ARGOS_RETENTION_RAW_STAT_DAYS`, `ARGOS_RETENTION_METRIC_DAYS`, `ARGOS_RETENTION_ROLLUP_1M_DAYS`, `ARGOS_RETENTION_ROLLUP_1H_DAYS` | 30, 7, 14, 14, 90, 365 | retention in days of transactions, transaction steps, SQL and external call statistics, metrics, per-minute and per-hour rollups ([section 7.4](#74-retention-audit-log-and-master-key)). A value set through the administration API wins over these |
| `ARGOS_METRICS_ALLOW_CIDRS` | loopback and private Docker ranges | clients allowed on the management port |
| `ARGOS_SECURITY_COOKIE_SECURE` | `true` | `false` only for a short evaluation over plain HTTP ([section 5](#choose-the-address-of-the-ui)) |

Secrets never go into `.env`: they stay in `secrets/` and reach the containers as files.

### 7.4 Retention, audit log and master key

**Changing the retention.** Edit the `ARGOS_RETENTION_*` variables in `.env` and restart the
server (`sudo ./argos-compose.sh compose up -d server`), or set the values through the
administration API (`PUT /api/v1/admin/settings/retention`); a value set through the API is kept
in PostgreSQL and wins over `.env` at every start. A longer retention applies at once and rewrites
no data. A shorter one must be confirmed (`"confirm": true`): the server then drops the days that
are now outside the retention in the background, at most 10 partitions a minute, and records the
change in the audit log (`RETENTION_CHANGED`). To see the retention of every table, its oldest day
and its size, or to apply the configured values without a restart, run the server's command line
in its container:

```
sudo ./argos-compose.sh compose exec -e JAVA_TOOL_OPTIONS= server java -Xmx256m   -cp @/opt/argos/app/jib-classpath-file io.argos.server.ServerApplication admin retention show
```

(`retention apply` applies and drops at once; add `--json` for machine-readable output.)

**Audit log retention.** The server keeps the audit log for `argos.retention.audit` (365 days by
default; it refuses to start with less than 90 days). A daily job at 04:30 server time creates the
coming months and drops whole months older than that with its own PostgreSQL account `argos_audit`
(`secrets/pg_audit_password`): the runtime account of the server can add audit rows but never
change or delete them, and the database itself refuses to drop audit rows younger than 90 days.

**Emergency retention.** When the ClickHouse disk is 90 % full, the server drops the oldest day
partitions, oldest table data first (transaction steps, then metrics and statistics, then
transactions), one day partition a minute until the disk is below 85 %, and never today's data or
the rollups. Each drop appears in the audit log (`RETENTION_EMERGENCY_DROP`), as a
`retention_emergency` event and in `argos_retention_emergency_drops_total`. From 95 % it stops
writing to ClickHouse and keeps the data in its write-ahead log (up to `argos.wal.max-bytes`) until
the disk is below 93 %. Freeing the disk can take more than 10 minutes. Add disk space or shorten
the retention before it comes to that.

**Dead-letter blocks.** A block of data that ClickHouse refuses three times with a schema, type or
parse error is moved to `/data/dead-letter` in the `argos-data` volume (directory 0700, files
0600, at most 1 GiB by default, `argos.writer.dead-letter.max-bytes`) and the server goes on with
the next data. Its rows count as server drops (`argos_collector_dropped_total{reason="dead_letter"}`,
the server drop alert and the collection status panel), and `GET /api/v1/admin/storage/health`
shows the blocks and bytes. The files hold collected data and are never deleted automatically:
find the cause in the server log (one line per block, with the ClickHouse error code), load a file
again with `INSERT INTO argos.<table> FORMAT RowBinaryWithNamesAndTypes` if the data matters, then
delete it.

**Master key.** The server refuses to start when `secrets/master_key` is missing, is not a 32-byte
key (64 hex characters or base64), or is readable by the group or other users (POSIX file
systems; on Windows file systems the permission check is not possible and the server only logs
that it skipped it). The key encrypts the notification channel settings, webhook signing keys,
command results and application salts in PostgreSQL. Keep it with the backups, but in a separate
place: a PostgreSQL backup without its key cannot be read. The steps to replace the key are in
the administration command guide (`argos-admin secrets rekey`).

## 8. Reverse proxy (HTTPS on 443)

For access from other computers, put the UI behind a reverse proxy that terminates HTTPS on port
443. `compose.proxy.yaml` adds an nginx proxy (image pinned by digest, configuration in
`config/proxy/nginx.conf`) to the stack. The tests check its Compose configuration, `nginx -t`,
and that it passes a large response whole to a slow client and forwards a large request body.
`argos-install.sh`
([quick install](#quick-install)) does the steps below for you, with the same certificate for the
proxy and for the gRPC port.

`argos-compose.sh up` checks after `docker compose up --wait` that every service runs, the proxy
included, and starts a service that Compose left created but not started once more (seen with
Compose 5.8: the proxy waits for the server's health check). `smoke.sh` fails when `ARGOS_PROXY=true`
and the proxy does not run or `443` is not published, and checks that HTTPS on 443 reaches the
server.

1. Place the proxy's certificate (with its chain) and its unencrypted key, issued for the name users
   type in the browser:

   | File | Content |
   |---|---|
   | `tls/proxy.crt` | certificate and intermediate CA certificates (PEM) |
   | `tls/proxy.key` | private key (PEM), mode `0600` |

2. Set in `.env`:

   ```sh
   ARGOS_PROXY=true
   ARGOS_WEB_PUBLIC_URL=https://argos.example.com
   ARGOS_HTTP_BIND=127.0.0.1
   ```

   `ARGOS_PROXY=true` makes `argos-compose.sh` add `compose.proxy.yaml`. `ARGOS_HTTP_BIND=127.0.0.1`
   is required with it: port `8080` stays reachable from this host only, so that no client bypasses
   the proxy (`argos-compose.sh up` refuses to start and `smoke.sh` fails with any other value).
   `ARGOS_PROXY_BIND` (default `0.0.0.0`) is the host address of `443`.

3. Run `sudo ./argos-compose.sh up`. On a running installation run `sudo ./argos-compose.sh down`
   first (without `--volumes`, the data stays): the `front` network is then recreated with the fixed
   subnet described below.

The overlay also makes the server trust the `X-Forwarded-*` headers from the proxy, so that the
client address (rate limits, audit log) and the `https` scheme come from the proxy:

- The proxy has a fixed address on the `front` network, `ARGOS_PROXY_IP` (default
  `172.16.240.254`) in the subnet `ARGOS_PROXY_SUBNET` (default `172.16.240.0/24`). The server
  accepts these headers from that address only. If your LAN uses this range, set both variables in
  `.env` to a free range; `argos-compose.sh` derives the server's setting from `ARGOS_PROXY_IP`.
- The proxy overwrites `X-Forwarded-For` with the address of the client that connects to it, so a
  value that the client sends itself is not kept.

If you use your own proxy instead, it must:

- be the only way to port `8080`. With the proxy on the same host set `ARGOS_HTTP_BIND=127.0.0.1`.
  With the proxy on another host, a host firewall such as ufw or firewalld does not restrict this
  port: Docker forwards a published port to the container before the firewall's INPUT rules see
  the packets (Docker documentation:
  [Packet filtering and firewalls](https://docs.docker.com/engine/network/packet-filtering-firewalls/)).
  Use one of these instead:
  - set `ARGOS_HTTP_BIND` to an address of the Argos host that only the proxy can reach, for
    example on a network between the proxy and the Argos host (`smoke.sh` checks that `8080` is
    published on that address only);
  - or allow only the proxy's address to port `8080` in the `DOCKER-USER` chain
    ([Docker with iptables](https://docs.docker.com/engine/network/firewall-iptables/)), or in a
    network firewall in front of the Argos host;
- terminate TLS with your certificate and forward to port `8080` of the server;
- pass `X-Forwarded-Proto`, so that the server sees HTTPS;
- set `X-Forwarded-For` to the client address it sees and overwrite any value the client sent, never
  append to it (in nginx `proxy_set_header X-Forwarded-For $remote_addr;`);
- pass WebSocket upgrades on `/ws` (real-time updates of the UI);
- accept request bodies up to 10 MB and keep idle connections for at least 65 seconds;
- not add security headers: the server sets them.

Then give the server both settings in `compose.override.yaml`:

```yaml
services:
  server:
    environment:
      SERVER_FORWARD_HEADERS_STRATEGY: native
      # The proxy's address as the server sees it, as a regular expression (dots escaped).
      SERVER_TOMCAT_REMOTEIP_INTERNALPROXIES: '192\.0\.2\.10'
```

Without `SERVER_TOMCAT_REMOTEIP_INTERNALPROXIES` the server would trust these headers from every
private and loopback address. A proxy on another host is seen with its own address. A proxy on the
same host that connects to `127.0.0.1:8080` is seen with the gateway address of the `front` network,
from which Docker forwards the published port (every other local connection to `127.0.0.1:8080`
comes from there too). Read it with
`docker network inspect argos_front --format '{{range .IPAM.Config}}{{.Gateway}}{{end}}'` (replace
`argos` with your `COMPOSE_PROJECT_NAME`). Docker chooses the subnet of `front` when it creates the
network, so the gateway can change after `down`: fix the subnet in `compose.override.yaml`
(`networks:` / `front:` / `ipam:` / `config:` / `- subnet: <range>`) so that the address and the
expression stay valid.

gRPC (`9100`) does not go through the proxy: agents connect to the server directly and the server
terminates TLS itself.

## 9. Connect the first agent

### Create an agent token

Each application needs an agent token. Create one on the Argos host while the stack runs (the server
must be healthy: the command runs the server's own token service, `argos-admin token create`, inside the
server container):

```sh
sudo ./argos-compose.sh token create --app order-api --env prod
```

| Option | Meaning |
|---|---|
| `--app <name>` | application name, as the agent reports it in `app.name` (1 to 64 characters `A-Z a-z 0-9 . _ -`); created if it does not exist |
| `--env <env>` | environment, as in `app.env` (`prod`, `staging`, ...; at most 32 characters) |
| `--expires-days <N>` | optional: the token expires after N days (1 to 3650; default 365). The default server alert rule for certificate and token expiry warns before a token expires |

The command prints the token **once**, with an agent configuration example. Argos keeps only its
SHA-256 hash, so keep the output on the screen until you store the token
([Store the token](#store-the-token)). An application can have at most 5 active tokens; a sixth is
refused with exit code 4. A token writes only to its own application, and to other environments of
the same application name that its agents register (at most 8). Each issued token is recorded in the
audit log (`TOKEN_ISSUED`), and so is a refused sixth attempt (result `rejected`, reason
`token_limit`).

### Get the agent jar

The simplest way: download the agent from the Argos server and let its `install.sh` do the rest of
this section (directories, modes, configuration, token file, pre-flight check, upgrades):
[Install the agent](agent.md).

```sh
wget https://argos.example.com/downloads/argos-agent.tar.gz
echo '<tarball SHA-256>  argos-agent.tar.gz' | sha256sum -c -
tar xzf argos-agent.tar.gz
sudo ./argos-agent/install.sh --app order-api --env prod --user app --server argos.example.com:9100 --jar-sha256 <jar SHA-256>
```

The server serves `/downloads/argos-agent.tar.gz` and `/downloads/argos-agent.jar` without sign-in,
always the agent of its own version, over HTTPS; the install guide of the UI fills in the SHA-256
values the server states (`GET /api/v1/about`, `agent_download`), so a file changed on the way is
refused before it is installed. The manual steps follow.

Build the agent jar on the build machine of [section 3](#3-get-the-files-and-the-server-image), from
the repository root. Like the server image, this build is recorded separately in the
[time budget](#13-time-budget-and-tester-checklist):

```sh
./gradlew :agent:agent-dist:agentJar
```

It is written to `agent/agent-dist/build/libs/argos-agent-<version>.jar` (for example
`argos-agent-0.0.0-SNAPSHOT.jar`). Copy it to the application host, together with the CA certificate
of [section 4](#4-prepare-the-grpc-certificate) (`tls/ca.crt` for an evaluation CA), for example
with `scp` into your home directory. The following commands run in that directory.

### Prepare the agent directory

On the application host, the agent's files live in `/opt/argos-agent`, owned by the user that runs
the application. That user cannot create directories in `/opt`, so create the directory and its log
directory with `sudo`. Set the two variables to the user and the group that run the application:

```sh
APP_USER=app
APP_GROUP=app
sudo install -d -m 0750 -o "$APP_USER" -g "$APP_GROUP" /opt/argos-agent
sudo install -d -m 0700 -o "$APP_USER" -g "$APP_GROUP" /opt/argos-agent/logs
```

Install the agent jar and the CA certificate, owned by the same user:

```sh
sudo install -m 0644 -o "$APP_USER" -g "$APP_GROUP" argos-agent-0.0.0-SNAPSHOT.jar /opt/argos-agent/argos-agent.jar
sudo install -m 0644 -o "$APP_USER" -g "$APP_GROUP" ca.crt /opt/argos-agent/argos-ca.crt
```

### Configure the agent

Write the agent configuration into a file `argos-agent.yml` in the current directory, with the
address of your Argos server and the application name and environment of the token:

```yaml
server:
  address: argos.example.com:9100
  tls:
    ca-file: /opt/argos-agent/argos-ca.crt
  token-file: /opt/argos-agent/token
app:
  name: order-api
  env: prod
log:
  dir: /opt/argos-agent/logs
```

Install it with mode `0640`, owned by the user that runs the application:

```sh
sudo install -m 0640 -o "$APP_USER" -g "$APP_GROUP" argos-agent.yml /opt/argos-agent/argos-agent.yml
```

`server.address` must be a name or address in the server certificate. `log.dir` is where the agent
writes its log (without it: `../logs` next to the agent jar, or a directory under the JVM's temporary
directory when that is not writable). [docs/agent-config.md](../agent-config.md) lists every agent
setting.

### Store the token

Write the token into a file that only the application's user can read, as that user and without
putting the token on a command line or into the shell history: run the command, paste the token from
the output of `token create`, press Enter and then Ctrl-D.

```sh
sudo -u "$APP_USER" sh -c 'umask 077 && cat > /opt/argos-agent/token'
```

The file `/opt/argos-agent/token` then has mode `0600` and belongs to the application's user.

### Start the application with the agent

Start the application with one more JVM option. Java 8 applications need 8u252 or later for TLS.

```sh
-javaagent:/opt/argos-agent/argos-agent.jar=config=/opt/argos-agent/argos-agent.yml
```

### Check the connection

1. The agent log reports the session with the server:

   ```sh
   sudo grep "collector session established" /opt/argos-agent/logs/argos-agent.log
   ```

2. Send a few requests to the application. Then, in the browser in which you are signed in to Argos,
   open `<public URL>/api/v1/apps?q=order-api` (with your application name). The answer lists the
   application with `instances_up` at `1` or more: the server has a live session with its agent.
   The application's name alone proves nothing, because `token create` registers the application
   before any agent connects (`instances_up` is then `0`); for the same reason the application
   selector at the top of the UI lists it from the moment its token exists. If the page answers
   `401`, open the UI (sign in again if it asks) and reload the page. The UI screens for
   applications and instances are not part of this version
   ([section 12](#12-not-available-in-this-version)).

## 10. Stop, restart and uninstall

| Task | Command | Data |
|---|---|---|
| stop | `sudo ./argos-compose.sh down` | kept in the volumes |
| start again | `sudo ./argos-compose.sh up` | |
| restart the server only | `sudo ./argos-compose.sh compose restart server` | |
| uninstall, delete all data | `sudo ./argos-compose.sh down --volumes` | **deleted**: monitoring data, users, apps, agent tokens, audit log |
| back up, restore | `sudo ./argos-compose.sh backup`, `sudo ./argos-compose.sh restore <set>` | [section 15](#151-backup-and-restore) |
| upgrade, roll back | `sudo ./argos-compose.sh upgrade --image <image>`, `upgrade --rollback` | [section 15](#152-upgrade-and-rollback) |
| diagnostic bundle for a support request | `sudo ./argos-compose.sh diag` | [section 15](#153-diagnostic-bundle) |

After `down --volumes` also delete `secrets/`, `tls/` and `.env` if you do not install again with them.

Do not run `argos-env-init.sh --force` on an installation whose volumes you keep: it generates new
database passwords, which no longer match the accounts stored in the volumes.

## 11. Troubleshooting

For problems of a running installation (ingest lag, disk, refused agents, outages), see the [runbook](../ops/runbook.md).

| Symptom | Cause and fix |
|---|---|
| `argos-env-init.sh` or `argos-compose.sh` exits with code 2 | a prerequisite is missing or an option is wrong; the message lists what (for example: not root on a Linux Docker Engine, Compose older than v2.24, less than 20 GB free disk, less than 7168 MiB of memory visible to Docker ([section 7.1](#71-memory)), a missing `tls/server.key`, a wrong mode or owner) |
| `argos-env-init.sh` exits with code 3 | a secret is empty, shorter than 12 characters or on the forbidden list. Generated secrets never are; replace or remove the files you placed in `secrets/` yourself |
| `up` fails with `port is already allocated` or `address already in use` | another program uses `8080` or `9100`. Find it with `sudo ss -ltnp`, stop it, or publish Argos on another host address (`ARGOS_HTTP_BIND`, `ARGOS_GRPC_BIND`) |
| the stack does not become healthy | read `sudo ./argos-compose.sh logs server` (and `clickhouse`, `postgres`). The first start creates the schemas; on slow disks raise `ARGOS_START_PERIOD` (for example `180s`) in `.env`, or give `up --timeout` more seconds |
| on a host with umask `027` or `077`, ClickHouse, PostgreSQL or the server cannot read its configuration files and never becomes healthy (`argos-compose.sh up` refuses to start and names the files) | the checkout left the configuration files that the containers read as their own users without read permission for others (files `0640`, directories `0750`). In `deploy/compose` run `sudo chmod -R a+rX ../clickhouse/config.d ../clickhouse/users.d ../postgres config`; these files hold no secrets |
| the server exits at start with a message about `tls.cert-file`, `tls.key-file` or the gRPC TLS certificate | the gRPC certificate or key is missing or unreadable for uid `10001` (after a renewal: run the `chmod` and `chown` commands of [section 4](#certificates-in-production) again), or the key is not unencrypted PKCS#8: if the first line of `tls/server.key` is not `BEGIN PRIVATE KEY` between dashes, convert the key as in [Option A](#option-a-a-certificate-from-your-organization) |
| the server refuses to start because of a password | a password file is empty, too short or a forbidden default (database accounts), or the administrator password violates the password policy (unattended installation). Replace the file and run `up` again |
| the setup wizard says the token is wrong or expired | the token is valid for 30 minutes after the server start and for one use, and a restart makes the previous token invalid. Restart the server (`sudo ./argos-compose.sh compose restart server`), then read the new token from the file: `sudo ./argos-compose.sh compose exec server cat /data/setup-token` (an older token from the log no longer works) |
| the sign-in page or the last step of the setup wizard says that the browser did not keep the session cookie, or signing in returns to the sign-in page | the browser does not keep the `Secure` session cookies over plain HTTP to a host other than `localhost` (`argos-env-init.sh` warned about this public URL), or `ARGOS_WEB_PUBLIC_URL` differs from the address in the browser. Open the UI at `http://localhost:8080` (on the host or through an SSH tunnel) or through the HTTPS reverse proxy, with that address in `ARGOS_WEB_PUBLIC_URL` ([section 5](#choose-the-address-of-the-ui)) |
| ClickHouse restarts or queries fail with a memory error | ClickHouse has too little memory for the load. Give the host more memory, or raise `ARGOS_CH_MEM` together with `ARGOS_CH_MAX_SERVER_MEMORY_USAGE` and the two per-query limits ([section 7.1](#71-memory)) |
| a warning that file modes cannot be checked | the files are on a file system without POSIX modes (Windows, NTFS). This is not a supported production setup; install on a Linux file system |
| on Docker Desktop for Windows, ClickHouse or the server does not start and its log shows `Input/output error` (EIO) for a configuration, secret or certificate file | Docker Desktop cannot hand a single file to a container whose user is not root (ClickHouse uid `101`, server uid `10001`) when the Windows path of that file is longer than about 180 characters. Keep the installation directory on a short path (for example `C:\argos\deploy\compose`). Docker Desktop is not a supported production setup ([section 2](#2-before-you-start)) |
| an agent logs a TLS or certificate error | `server.address` is not in the certificate's names, or `server.tls.ca-file` is not the CA that signed it |
| `up` or `argos-install.sh` says `these services do not run: proxy (created none)`, or nothing answers on 443 | Compose created the proxy but did not start it, and starting it once more did not help either. Read `sudo ./argos-compose.sh logs proxy` (certificate or key not readable, port 443 in use: `sudo ss -ltnp`), fix it and run `sudo ./argos-compose.sh up` again |
| `argos-install.sh` exits with code 2 and names the certificate | the certificate does not name `--domain` (a wildcard covers one label), the key belongs to another certificate, the key is encrypted, the first certificate is a CA, or it expired. Nothing was changed |
| a Java agent refuses the server certificate although browsers accept it | the certificate file has no intermediate CA certificates (browsers often fetch them, Java does not). Put the full chain in `tls/server.crt`: `sudo ./argos-install.sh --cert <full chain> --key <key> --force`, or `--chain <intermediates>` |
| `token create` exits with code 4 | the application already has 5 active agent tokens |
| the server exits at start with a message about `argos.master-key-file` | `secrets/master_key` is missing, malformed or has a mode other than `0600` (owner `10001` on a Linux Docker Engine). Restore the key from your backup; never generate a new one for an existing installation, or the stored secrets can no longer be read ([section 7.4](#74-retention-audit-log-and-master-key)). On Docker Desktop (Windows, macOS, WSL; not a supported production setup, [section 2](#2-before-you-start)) the files in `secrets/` show as `0777` inside the containers: give them the owner and mode from a container, in `deploy/compose` (PowerShell: `"${PWD}\secrets:/s"`; Git Bash: `MSYS_NO_PATHCONV=1` before `docker` and `"$(pwd -W)/secrets:/s"`), then start again: `docker run --rm --network none --user 0 --entrypoint sh -v "$PWD/secrets:/s" argos-server:0.0.0-SNAPSHOT -c 'chown 10001:10001 /s/* && chmod 0600 /s/*'` |
| `token create` says the server service is not running or not healthy | start the stack (`sudo ./argos-compose.sh up`) and wait until `sudo ./argos-compose.sh status` shows the server healthy: the token is issued by the running server |
| `upgrade` exits with code 2 | nothing was changed: the stack is not healthy, the image is missing or has no version label, or the new version is older or skips a major version (the message says which) |
| `upgrade` exits with code 1 | nothing was changed: the pre-upgrade backup failed (the message of `backup.sh` above names the cause) |
| `upgrade` exits with code 8 | the server did not become healthy with the new image. Read `sudo ./argos-compose.sh logs server`, then go back with `sudo ./argos-compose.sh upgrade --rollback --yes` ([section 15.2](#152-upgrade-and-rollback)) |

## 12. Not available in this version

These are planned and not part of this version:

- published demo images (build them locally, [section 14](#14-demo-profile));
- installation from a `tar.gz` archive with systemd, and an air-gapped bundle;
- released, signed server images for amd64 and arm64;
- an `argos-admin` command that resets an administrator's password.

Applications, agent tokens, instances and users are managed in the UI under **Administration**
(**Applications** with the installation guide and the token shown once, **Agent tokens** for rotation
and revocation, **Instance management**, **Users**); `argos-compose.sh token create` and the
administration API (`/api/v1/admin/apps/{appId}/tokens`) remain available. An instance's detail page,
the XLog screen and the transaction detail show what an agent sends ([section 9](#check-the-connection)).

## 13. Time budget and tester checklist

The budget for a first installation by someone who has not worked on Argos, on a clean VM, with this
guide only. Downloads (source, build dependencies, images) are not counted. Building the server
image and the agent jar from the source is recorded separately: released server images and agent
jars will replace those steps.

| # | Step | Section | Budget |
|---|---|---|---|
| 1 | Check the host (Docker, Compose, `openssl`, memory, disk) | [2](#2-before-you-start) | 3 min |
| 2 | Get the files | [3](#3-get-the-files-and-the-server-image) | 2 min |
| - | Build the server image (recorded separately) | [3](#3-get-the-files-and-the-server-image) | not counted |
| 3 | Prepare the gRPC certificate | [4](#4-prepare-the-grpc-certificate) | 4 min |
| 4 | Generate configuration and secrets | [5, step 1](#step-1-generate-the-configuration-and-the-secrets) | 2 min |
| 5 | Start the stack until healthy | [5, steps 2-3](#step-2-start-the-stack) | 4 min |
| 6 | Smoke test | [5, step 4](#step-4-run-the-smoke-test) | 2 min |
| 7 | Create the first administrator | [5, step 5](#step-5-create-the-first-administrator) | 3 min |
| - | Build the agent jar (recorded separately) | [9](#get-the-agent-jar) | not counted |
| 8 | Connect the first agent: token, files on the application host, start, check | [9](#9-connect-the-first-agent) | 8 min |
| | **Total (steps 1-8)** | | **28 min** (limit 30 min) |

Tester checklist: copy these tables, write down the clock time at the start and the end of each step,
and note every place where the guide was unclear or wrong.

| Field | Value |
|---|---|
| Tester (has not worked on Argos: yes / no) | |
| Date | |
| Host: OS and version, CPU, RAM, disk | |
| `docker version` / `docker compose version` | |
| Source revision of this guide | |
| Download time (source, images), not counted | |
| Build time of the server image and of the agent jar, recorded separately | |

| # | Step | Start | End | Minutes | Problems, unclear text |
|---|---|---|---|---|---|
| 1 | Check the host | | | | |
| 2 | Get the files | | | | |
| - | Build the server image | | | | |
| 3 | Prepare the gRPC certificate | | | | |
| 4 | Generate configuration and secrets | | | | |
| 5 | Start the stack until healthy | | | | |
| 6 | Smoke test | | | | |
| 7 | Create the first administrator | | | | |
| - | Build the agent jar | | | | |
| 8 | Connect the first agent | | | | |
| | **Total (steps 1-8)** | | | | |

Result:

- total of steps 1-8 within 30 minutes (yes / no);
- `smoke.sh` passed (yes / no);
- the agent log contains `collector session established` (yes / no);
- after requests to the application, `<public URL>/api/v1/apps?q=<application>` in the signed-in
  browser shows `instances_up` at `1` or more ([section 9](#check-the-connection)) (yes / no).

## 14. Demo profile

The demo profile runs Argos with two sample applications and generated traffic on one machine, so
that you can look at every screen with data a minute after the start. It needs no certificate and no
agent setup.

**Evaluation only.** In the demo the agents send their data over plaintext gRPC (inside the internal
Docker network), the UI shows the banner "DEMO MODE: plaintext gRPC enabled, sample traffic", and a
load generator produces traffic. Never connect agents of real applications to it and never keep real
data in it; for that, install as in sections 2 to 9.

### What it runs

| Service | What it does |
|---|---|
| `server`, `clickhouse`, `postgres` | Argos, as in a normal installation, in demo mode: plaintext gRPC accepted, the demo banner, the two demo applications and their agent tokens registered at the start, the recommended alert rules applied |
| `demo-db` | The database of the demo applications (PostgreSQL, not the one of Argos) |
| `sample-app-a` (`order-api`) | A sample application with the agent: orders, slow and failing requests, an N+1 query, a checkout that calls `payment-api`, and a settlement batch (`@Scheduled`) every 2 minutes |
| `sample-app-b` (`payment-api`) | The second application with the agent; about one call in five fails on purpose, so that the error-rate alert of `order-api` fires |
| `load-generator` | 50 requests a second to `order-api`: normal 70 %, slow (300 ms to 3 s) 10 %, errors (500 and `sendError`) 5 %, N+1 (21 SQL statements) 5 %, checkout through `payment-api` 10 % |

The demo services publish no port and sit on the internal network only. The host ports are the
usual `8080` (UI) and `9100` (gRPC), published on `127.0.0.1` by default. The agent configuration is
the production default (no bind parameter values, masked client addresses), so the demo shows what a
default installation collects.

### Before you start

- Docker Engine 24 or later with the Compose plugin v2.24 or later, or Docker Desktop.
- At least 7396 MiB of memory visible to Docker (an "8 GB" Docker Desktop is enough; more makes the
  demo faster) and 20 GB of free disk. `argos-env-init.sh --demo` reserves 1.5 GiB for the demo
  services and plans the rest as in [section 7.1](#71-memory).
- Until the images are published, JDK 21 and the source tree to build them (section 3).

### Run it

1. Build the three images once, in the repository root (the first build downloads the build
   dependencies and takes several minutes):

   ```sh
   ./gradlew :server:jibDockerBuild :sample-apps:demo-app:jibDockerBuild :sample-apps:load:jibDockerBuild
   ```

2. Prepare the demo. On a Linux Docker Engine run it with `sudo`, as every command below (the secret
   files are given to uid `10001`, the user of the containers):

   ```sh
   cd deploy/compose
   ./argos-env-init.sh --demo
   ```

   `--demo` generates the secrets of a normal installation, the administrator password
   (`secrets/admin_password`), an agent token for each demo application
   (`secrets/demo_order_api_token`, `secrets/demo_payment_api_token`) and the password of the demo
   database (`secrets/demo_db_password`), all `0600`. Into `.env` it writes `ARGOS_DEMO_MODE=true`,
   `COMPOSE_FILE` (with `compose.demo.yaml`) and `COMPOSE_PROFILES=demo`, so that plain
   `docker compose` commands in this directory use the demo; no secret is written into `.env`.
   Options: `--http-bind` and `--grpc-bind` (default `127.0.0.1`), `--public-url` (default
   `http://localhost:8080`), `--ip-mode` (default `masked`).

   **Docker Desktop (Windows, macOS, WSL):** nothing to do. The files in `secrets/` show as `0777`
   inside the containers there; the demo overlay (`compose.demo.yaml`) sets
   `ARGOS_SECURITY_MASTERKEY_PERMISSIVE=true`, so the server skips the permission check of its
   master key file and logs a warning at every start (a missing or malformed key still stops it).
   Only the demo does this: a production installation keeps the check (troubleshooting in
   [section 11](#11-troubleshooting)).

3. Start it:

   ```sh
   docker compose --profile demo up -d
   ```

   (`./argos-compose.sh up` does the same, checks the files first and waits until every service is
   healthy.)

4. Open `http://localhost:8080` and sign in as `admin` with the password from the file:

   ```sh
   cat secrets/admin_password
   ```

   The UI asks you to choose a new password first. XLog points of `order-api` and `payment-api`
   arrive within about a minute of the start.

5. Look around: the dashboard of `order-api`; XLog with slow points and errors; a checkout
   transaction and its trace through `payment-api`; an N+1 transaction (`/api/orders/{id}/items`, 21
   SQL statements) in the transaction detail; the SQL and error statistics; the batch transactions
   (kind `BATCH`, every 2 minutes); and, after about 8 minutes, the `order-api` error-rate alert.

6. Remove the demo and all its data:

   ```sh
   docker compose --profile demo down -v
   ```

   To run it again from scratch, also delete `.env` and `secrets/` and start at step 2.

### Troubleshooting the demo

| Symptom | Cause and fix |
|---|---|
| `up` says `pull access denied` for `argos-server`, `argos-demo-app` or `argos-demo-load` | the images are not built: step 1 |
| `argos-env-init.sh` exits with code 2 and names the memory | Docker sees less than 7396 MiB: give Docker Desktop (Settings, Resources) or the host more memory |
| `up` fails with `port is already allocated` | another program uses `8080` or `9100` on `127.0.0.1`: stop it, or prepare the demo again with other bind addresses |
| the server log shows a warning that the master key file is readable by group or others (`argos.security.master-key.permissive`) | expected in the demo: on Docker Desktop the files in `secrets/` show as `0777` inside the containers, and the demo overlay skips this check. A production installation does not ([section 11](#11-troubleshooting)) |
| no data after two minutes | `docker compose --profile demo ps` shows which service is not running or healthy; `docker compose --profile demo logs sample-app-a` (or `server`) shows why |

## 15. Backup, upgrade and diagnostics

Run these commands in `deploy/compose`, with `sudo` on a Linux Docker Engine like the others.

### 15.1 Backup and restore

`sudo ./argos-compose.sh backup` runs `./backup.sh` with the same options. It always dumps the
PostgreSQL database (users, applications, agent token hashes, alert rules, the encrypted channel
settings and command results, the audit log) and, with `--clickhouse`, backs up the collected data
in ClickHouse to the external directory `ARGOS_CH_BACKUP_DIR` (it refuses a directory on the disk
of the ClickHouse data). The backup sets go to `ARGOS_BACKUP_DIR` (default `./backups`; put it on
another disk or machine), one directory per set with mode `0700` and files `0600`; sets older than 7
days are deleted. `--encrypt age:<recipient>` or `--encrypt gpg:<key id>` encrypts the dump with
`age` or GnuPG when that tool is already installed on the host; nothing is downloaded.

A backup does not contain `secrets/` or `tls/`. Keep `secrets/master_key` in a separate safe place:
without it the channel settings and command results of a restored backup cannot be read. Backups
contain personal data the agents collected (IP addresses, user IDs, SQL text) and command results;
protect them like the installation itself.

`sudo ./argos-compose.sh restore <backup set>` runs `./restore.sh`: it first checks that the master
key belongs to the backup and refuses with exit code 1 without changing anything when it does not,
then stops the server, restores PostgreSQL (and ClickHouse with `--clickhouse`), lets the server
migrate the schema forward, starts it and runs a consistency check. When the PostgreSQL backup is
older than the ClickHouse data it warns of the point-in-time mismatch.

For a daily backup add a line like this to root's crontab (`sudo crontab -e`):

```
0 1 * * * cd /opt/argos/deploy/compose && ./argos-compose.sh backup >>/var/log/argos-backup.log 2>&1
```

All options, the exit codes, restoring on a new host and the restore rehearsal are in
[docs/ops/backup-restore.md](../ops/backup-restore.md) and
[docs/ops/recovery-rehearsal.md](../ops/recovery-rehearsal.md).

### 15.2 Upgrade and rollback

Upgrade the server first; agents follow when their applications restart. A server `X.Y` accepts
agents `X.(Y-2)` to `X.Y`. Pause alert notifications for the planned stop (about 10 minutes at
most); agents keep their data for about 2 minutes and reconnect.

1. Get the new server image into the local image store (or give a registry reference that can be
   pulled).
2. Run:

   ```sh
   sudo ./argos-compose.sh upgrade --image argos-server:<new version>
   ```

The command checks that the stack is healthy and reads the versions from the image label
`org.opencontainers.image.version`. It refuses (exit code 2, nothing changed) an older version and a
skipped major version, and does nothing (exit code 0) when the version runs already. It warns about
connected agents whose version the new server will not accept. Then, after you confirm (or with
`--yes`):

1. `backup.sh --label pre-upgrade-<from>-<to>`: a PostgreSQL backup. If it fails, the upgrade stops
   with exit code 1 and nothing is changed;
2. it writes `upgrade-state.json` (`0600`: the previous image and its id, the backup set) and sets
   `ARGOS_SERVER_IMAGE` in `.env` (its mode and owner stay). A value of `ARGOS_SERVER_IMAGE` in your
   environment wins over `.env`; the command warns about it;
3. it starts the server with the new image and waits until it is healthy (up to 10 minutes). The
   server migrates the PostgreSQL and ClickHouse schemas at its start;
4. it runs `argos-admin consistency check` for yesterday and shows the result (report only) and the
   duration.

If the new server does not become healthy, the command exits with code 8. Read
`sudo ./argos-compose.sh logs server`, then roll back:

```sh
sudo ./argos-compose.sh upgrade --rollback
```

The rollback sets the previous image in `.env`, restores PostgreSQL from the pre-upgrade backup
(`restore.sh`) and starts the server again. PostgreSQL changes made since the backup (users, tokens,
rules, audit rows) are lost; the ClickHouse data stays (the previous version ignores new columns).
A rollback is possible once per upgrade.

| Exit code | Meaning |
|---|---|
| 0 | upgraded, rolled back, or the version runs already |
| 1 | the backup or the rollback failed; the message says what was changed |
| 2 | refused or a prerequisite missing; nothing was changed |
| 8 | the server was replaced but did not become healthy: roll back |

### 15.3 Diagnostic bundle

For a problem report, create a diagnostic bundle and read it before you send it on:

```sh
sudo ./argos-compose.sh diag --since 24h --out /tmp
```

It writes `argos-diag-compose-<host>-<time>.tar.gz` (mode `0600`) to `--out` (default: the current
directory) with:

- the server's own bundle (`argos-admin bundle` in the server container, or in a new container of
  the server image when the server does not run): the server log of the period (`--since`, 1 hour to
  7 days), the effective configuration, versions, migrations, storage state, instances and token
  prefixes, all with secrets masked by the server;
- what the server cannot see: `docker compose ps`, the images with their ids, digests and labels,
  the names and SHA-256 of the compose files, `.env` with every value of a key that names a
  password, token, secret, key or credential replaced by `****`, the last 1000 lines of the
  ClickHouse and PostgreSQL container logs, the Docker and Compose versions and the disk usage seen
  by ClickHouse;
- `manifest.json`, which says which parts could be collected.

Tokens (`argos_...`), URL user information, 64-digit hexadecimal values and `password=`-style
values are masked as well. The bundle never contains anything from `secrets/` or `tls/`, the output
of `docker compose config` (it would show the ClickHouse password hashes) or the server's console
(it shows the setup token of a new installation). List the content with `tar -tzf <file>`. Exit
codes: 0 written (also when a part could not be collected), 1 not written, 2 usage error or no
Docker.

## 16. Database monitoring drivers

Argos monitors PostgreSQL, MySQL, SQL Server and Oracle (self-hosted, Amazon RDS and Aurora) through
a read-only monitoring account (Administration > Database monitoring). The PostgreSQL and SQL Server
JDBC drivers ship with Argos. MySQL Connector/J and Oracle ojdbc are not shipped (their licenses do
not allow it): download them from the vendor and put the jars into `drivers/` next to `compose.yaml`.
The server sees that directory read-only at `/data/drivers`.

- Several versions may sit side by side, for example `ojdbc8-19.x.jar` (Oracle 11g and 12c) next to
  `ojdbc11-23.x.jar` (19c and later), or Connector/J 8.0 (MySQL 5.6 and 5.7) next to 9.x (8.0 and
  later). Each database uses the newest driver that supports its server version unless a driver is
  selected for it. For SQL Server 2012 and 2014 add `mssql-jdbc-11.2.x.jre11.jar`.
- Put `orai18n.jar` of the same version next to the Oracle driver when the database uses a
  non-Unicode character set.
- The jars must not be writable by other users of the host (`chmod 644`, directory `755`): Argos
  does not load jars that others can change.
- The drivers panel of Administration > Database monitoring lists each jar with its version and
  SHA-256; compare it with the vendor's published checksum. Changes are picked up within 30
  seconds, no restart needed.

### Amazon RDS and Aurora: CloudWatch metrics

SQL cannot read the host figures of a managed database (CPU, memory, disk queue, free storage,
IOPS). For a target of type Amazon RDS or Aurora, the "CloudWatch metrics" part of the form makes
Argos read them from CloudWatch every minute, with the RDS events (Multi-AZ failovers among them).

1. Create a read-only IAM policy (the same text is on the form):

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "ArgosCloudWatchRead",
         "Effect": "Allow",
         "Action": [
           "cloudwatch:GetMetricData",
           "rds:DescribeDBInstances",
           "rds:DescribeDBClusters",
           "rds:DescribeEvents"
         ],
         "Resource": "*"
       }
     ]
   }
   ```

2. Attach it to an IAM user and create an access key for that user ("Access key of an IAM user"), or attach it to
   the role of the EC2 instance or ECS task Argos runs on ("Server's own role"). With a
   role to assume, attach the policy to that role, let the key's user or the instance role call
   `sts:AssumeRole` on it, and give its ARN and, if its trust policy requires one, the external ID.
3. Give the RDS instance identifier when the host is not the instance endpoint (cluster, reader or
   proxy endpoints) and press "Test CloudWatch access" before saving.

- The secret access key is write-only: it is stored encrypted with the master key and never shown
  again; to keep it when editing, leave both key fields empty.
- Argos calls only `monitoring`, `rds` and `sts` of the target's region over HTTPS (port 443).
  Through a proxy, add `-Dargos.integrations.cloudwatch.proxy=http://proxy.example.com:3128` to
  `ARGOS_SERVER_JAVA_OPTS` in `.env` (without it, the JVM's `https.proxyHost` and `https.proxyPort`
  apply). The `HTTPS_PROXY` environment variable is not used.
- `GetMetricData` is billed per metric: one instance read every minute is about 30,000 metrics a
  day. Argos stops a database at 50,000 metrics a day and the server at 1,000,000
  (`argos.integrations.cloudwatch.max-metrics-per-target-per-day`, `.max-metrics-per-day`); a
  longer interval on the form costs less.
- Problems show on the database's collection status as the `cloudwatch` item with a reason and a
  hint, for example the missing IAM action.

### AWS accounts: EC2 instances and MSK clusters

An AWS account connection makes Argos find the EC2 instances and the provisioned MSK clusters of
the regions you choose and watch them without an agent: EC2 status checks and scheduled events
every minute (no CloudWatch cost), and CPU, network and disk from CloudWatch every 5 minutes; MSK
cluster state, offline and under-replicated partitions, broker disk and CPU, and consumer lag per
group and topic. The alert templates `ec2_*` and `msk_*` (Alerts > Templates) turn them into alerts,
and the critical ones declare an incident for the team that owns the instance or cluster.

1. Create a read-only IAM policy:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "ArgosAwsAccountRead",
         "Effect": "Allow",
         "Action": [
           "ec2:DescribeInstances",
           "ec2:DescribeInstanceStatus",
           "kafka:ListClustersV2",
           "kafka:DescribeClusterV2",
           "kafka:ListNodes",
           "cloudwatch:ListMetrics",
           "cloudwatch:GetMetricData"
         ],
         "Resource": "*"
       }
     ]
   }
   ```

2. Attach it to an IAM user and create an access key ("Access key of an IAM user"), or to the role
   of the EC2 instance or ECS task Argos runs on ("Server's own role"). To assume a role, attach the
   policy to that role, allow `sts:AssumeRole` on it, and give its ARN and external ID.
3. Add the connection under Administration > Integrations > AWS accounts (or
   `POST /api/v1/admin/aws-accounts`): regions, services (EC2, MSK), the EC2 tag filter (for
   example `env=prod`), the EC2 tag keys whose values become the host's env, team and name, and the
   MSK clusters whose total inflow should never stop. Press "Test" before saving: it shows the AWS
   account, what was found, and the IAM action of any denied call.

- The secret access key is write-only, stored encrypted with the master key and never shown again.
- A host is named by its `Name` tag and identified by its private DNS name, with the alias
  `ec2:<instance id>`, so a Java agent or host agent on the same instance joins the same host. The
  team tag assigns a new host to the Argos team of that name (teams you assigned by hand are kept).
- A terminated instance reports "not running" for 24 hours and is then archived.
- `GetMetricData` is billed per metric (USD 0.01 per 1,000). The connection shows its monthly
  estimate; a save whose estimate exceeds the account's cap (USD 50 by default) is refused with
  `cost_limit`. A new connection, or a newly enabled region or service, is discovered during the
  save (the same calls as the test) to check this; if that discovery fails, the connection is
  saved but requests no CloudWatch metric until Argos has listed it and checked the cap
  (`cost.status` `pending`).
- A connection that grows past its cap keeps its status checks and requests only the CloudWatch
  metrics the cap pays for: first those of the alerts that open incidents (MSK controller, offline
  and under-min-ISR partitions, inflow of watched clusters), then those of the other alert
  templates, then the rest, in a fixed order. The connection shows `cost.status`
  `cost_limited` with the estimate, the cap and what was left out, the server log has one warning
  per change, and the server meter `argos_aws_cost_limited{account}` is 1. Raise the cap or narrow
  the tag filter to collect everything. The meter `argos_aws_cloudwatch_metrics_requested_total`
  counts what was requested.
- Argos calls only `ec2`, `kafka`, `monitoring` and `sts` of the chosen regions over HTTPS, through
  the same proxy setting as the RDS CloudWatch metrics above. MSK Serverless is not supported.
- Problems show per region and service (`ec2`, `msk`, `cloudwatch`) with a reason, a hint and the
  missing IAM action.

#### CloudWatch depth: points, agent metrics, extra metrics and tags

- **Every point once.** Each poll writes every completed CloudWatch point after the last one it
  wrote. A period is written once its end plus the settle time (3 minutes by default, 1 to 15 on
  the connection) has passed, so a late CloudWatch point is never cut short. After a server
  restart, or after failed polls, the next poll fills the gap, at most 3 hours back.
- **Period.** `auto` (the default) reads one-minute points from instances with detailed
  monitoring and five-minute points from the others; `60` or `300` fixes it. The period does not
  change the cost (CloudWatch bills per metric requested), the CloudWatch interval does.
- **EC2 metrics.** Besides CPU, network and disk, Argos reads packets in and out per second, the
  EBS IO and byte balances (burstable Nitro volumes) and, for t-family instances, the CPU credit
  usage and surplus balance: 11 metrics an instance, 3 more for t-family.
- **CloudWatch agent.** If the instances run the CloudWatch agent, Argos reads `mem_used_percent`,
  `swap_used_percent`, `disk_used_percent` and `disk_inodes_free` (free inodes) from the agent's
  namespace (`CWAgent` by default; empty turns it off) onto the same host, disks by mount path (16
  an instance). The agent must add the instance id to its metrics:

  ```json
  {
    "metrics": {
      "namespace": "CWAgent",
      "append_dimensions": { "InstanceId": "${aws:InstanceId}" },
      "metrics_collected": {
        "mem": { "measurement": ["mem_used_percent"] },
        "swap": { "measurement": ["swap_used_percent"] },
        "disk": { "measurement": ["used_percent", "inodes_free"], "resources": ["*"] }
      }
    }
  }
  ```

  Agents without `InstanceId` show the warning `cwagent_no_instance_id` and are skipped. The alert
  templates `ec2_disk_full` (declares an incident) and `ec2_memory_high` use these metrics; a host
  that is down holds them back.
- **Extra metrics.** Up to 50 entries of any CloudWatch namespace, metric and statistic with
  dimension conditions (`name=value`, `name=*` for any value). The presets fill in typical
  entries for Application and Network Load Balancers, NAT gateways, EBS volumes, SQS queues and
  Lambda functions. A series is stored as `aws_cw_<namespace>_<metric>` (for example
  `aws_cw_applicationelb_requestcount`) on a new `aws_resource` entity named by the resource
  dimension's value (the load balancer, queue or function), or on the EC2 host when it has an
  `InstanceId` dimension; the other dimensions become labels. At most 500 series an entry and
  5,000 a connection are read (`extra_metrics_capped`), and extra metrics are the first left out
  when the cost cap is reached. The connection's teams see its `aws_resource` entities; without
  teams only administrators do. The API lists them at `GET /api/v1/aws/resources`.
- **Tags.** By default every EC2 tag becomes a host tag (at most 50; `aws:` keys never). Leave
  tags out by key with glob patterns (for example `secret*`, `*-owner-email`), or turn the import
  off to keep only the env, team and name tags.
- **VPC endpoints.** To reach AWS through VPC interface endpoints, give per service
  (`monitoring`, `ec2`, `sts`, `kafka`) and optionally per region the endpoint URL, for example
  `https://vpce-0a1b2c3d4e5f.monitoring.ap-northeast-2.vpce.amazonaws.com`. Only the service's own
  AWS endpoint names are accepted (https, port 443, no path); with private DNS turned on for the
  endpoint, no override is needed.
- **Collection health.** Every minute Argos writes `aws_collection_ok` (1 or 0) per connection,
  region and item (`ec2`, `msk`, `cloudwatch`, `cwagent`, `extra_metrics`). The alert template
  `aws_collection_failing` warns when an item has not worked for 15 minutes, for example after a
  key expired, a permission was removed or the cost cap left nothing to request.

#### A role per AWS account (external ID, CloudFormation, several accounts)

Argos shows an external ID on every connection (a random UUID made when the connection is
created; regenerate it, or type your own, on the connection). Put it in the trust policy of the
role Argos assumes so that only this connection can assume it.

1. Note the principal Argos runs as: the IAM user of its access key, or the role of the EC2
   instance or ECS task of the server. Allow it to assume the role, for example:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Action": "sts:AssumeRole",
         "Resource": "arn:aws:iam::*:role/ArgosReadOnly"
       }
     ]
   }
   ```

2. In each account to watch, create the role with this CloudFormation template (AWS Console >
   CloudFormation > Create stack, or `aws cloudformation deploy --template-file argos-role.yaml
   --stack-name argos-read-only --capabilities CAPABILITY_NAMED_IAM --parameter-overrides
   ArgosPrincipalArn=<principal ARN> ExternalId=<external ID>`):

   ```yaml
   AWSTemplateFormatVersion: "2010-09-09"
   Description: Read-only role for Argos (EC2, MSK and CloudWatch metrics)
   Parameters:
     ArgosPrincipalArn:
       Type: String
       Description: ARN of the IAM user or role the Argos server runs as
     ExternalId:
       Type: String
       Description: The external ID shown on the Argos connection
       MinLength: 2
   Resources:
     ArgosReadOnlyRole:
       Type: AWS::IAM::Role
       Properties:
         RoleName: ArgosReadOnly
         MaxSessionDuration: 3600
         AssumeRolePolicyDocument:
           Version: "2012-10-17"
           Statement:
             - Effect: Allow
               Principal:
                 AWS: !Ref ArgosPrincipalArn
               Action: sts:AssumeRole
               Condition:
                 StringEquals:
                   sts:ExternalId: !Ref ExternalId
         Policies:
           - PolicyName: ArgosAwsAccountRead
             PolicyDocument:
               Version: "2012-10-17"
               Statement:
                 - Effect: Allow
                   Action:
                     - ec2:DescribeInstances
                     - ec2:DescribeInstanceStatus
                     - kafka:ListClustersV2
                     - kafka:DescribeClusterV2
                     - kafka:ListNodes
                     - cloudwatch:ListMetrics
                     - cloudwatch:GetMetricData
                   Resource: "*"
   Outputs:
     RoleArn:
       Value: !GetAtt ArgosReadOnlyRole.Arn
   ```

3. Add one connection per account with the role ARN from the stack's output, the external ID and
   the access method of step 1, then press "Test": it shows the 12-digit account the role belongs
   to.

For many accounts of an AWS Organization, deploy the same template from the management account
as a StackSet (service-managed permissions, the organizational units to watch). A StackSet takes
one `ExternalId` value for all accounts: type that value as the external ID of each connection.
Give each connection its teams so that the owners of an account see its resources.


## 17. Kiosk displays and alert sound

A wall display opens a supported screen with `?kiosk=1` (overview, dashboard, active transactions).
It follows the alert sound settings of the account it is signed in with (My account > Alert sound
and desktop notifications); `alert_sound=on` or `alert_sound=off` in its URL overrides the sound
switch for that display only, for example `https://argos.example.com/overview?kiosk=1&alert_sound=on`.
Unacknowledged critical alerts repeat their alarm at the account's repeat interval until someone
acknowledges them.

Browsers do not play sound until someone has clicked or tapped the page once. The kiosk badge then
says "Sound blocked, tap the screen"; one tap anywhere starts the sound. A display that nobody can
touch needs the browser started with its autoplay policy relaxed for that profile, for example
Chromium or Chrome with `--autoplay-policy=no-user-gesture-required` (use a dedicated browser profile
for the display). Argos does not work around the policy. The sound is made by the browser itself: no
sound files are loaded and nothing is requested from outside the Argos server, and nothing sounds
while no Argos tab is open.

## 18. SNMP traps

Argos can receive SNMP traps and informs (v1, v2c, v3) from the network devices it polls, match
them to their device, group repeats and keep them for 30 days (7 to 90). The listener is off by
default and no UDP port is published until you turn both on.

### Turn it on

1. Publish the port. In `.env` set

   ```sh
   ARGOS_SNMP_TRAPS=true
   # optional: another host port or a single host address
   # ARGOS_SNMP_TRAP_PORT=162
   # ARGOS_SNMP_TRAP_BIND=0.0.0.0
   ```

   and run `sudo ./argos-compose.sh up`. `argos-compose.sh` adds `compose.snmp-traps.yaml`, which
   publishes host UDP `ARGOS_SNMP_TRAP_BIND:ARGOS_SNMP_TRAP_PORT` to the container's `9162/udp`.
   `./smoke.sh` accepts this UDP port only while `ARGOS_SNMP_TRAPS=true`.
2. Allow the port in the host firewall from your device networks only (for example `ufw allow from
   10.20.0.0/16 to any port 162 proto udp`). Do not expose it to the Internet.
3. Create a trap credential: Administration > Network > Credentials, usage "trap". For v1 and v2c
   give the community and the source range of the devices; a trap with an unknown community or from
   outside the range gets no answer and is only counted. For v3 give the user, an authentication
   protocol and password (noAuthNoPriv is refused) and, recommended, a privacy protocol and password.
4. Turn the listener on: Administration > Network > SNMP traps, "Receive traps". The same page shows
   Argos's SNMP engine ID, the listener state, the counts of the last hour and the share of traps
   whose source address was rewritten.

Traps are matched only to devices that Argos polls, in this order: the v3 engine ID learnt while
polling, the v1 agent-addr, the `snmpTrapAddress.0` varbind, then the UDP source as the device's
management address or one of its interface addresses. Traps that match no device are kept for
administrators, and the page lists the sources that send them most.

### Keep the sender's address

Matching by source address needs the real sender address. Docker keeps it for an IPv4 port
published on a Linux Docker Engine (the default bind `0.0.0.0` publishes IPv4 only). Docker rewrites
it to the container gateway for IPv6, on Docker Desktop (Windows, macOS) and for senders on the
Argos host itself. Argos marks those traps `source_rewritten` and matches them only by the engine ID,
the agent-addr or `snmpTrapAddress.0`. If the share of rewritten addresses is high, publish the port
over IPv4 on a Linux host, or configure the devices to send v3 traps (matched by engine ID) or to
include `snmpTrapAddress.0`.

### Configure the devices

The exact commands depend on the device; every device needs the same four facts:

| Setting | Value |
|---|---|
| Trap receiver (host) | the address of the Argos host as the device reaches it |
| UDP port | `ARGOS_SNMP_TRAP_PORT` (default `162`) |
| Version and security | v2c with the community of the trap credential, or v3 with its user, authentication and privacy (authPriv) |
| Notification type | trap, or inform where the device should retry until Argos acknowledges |

For v3 traps the device is the authoritative engine: Argos localizes the keys with the device's own
engine ID, nothing else to configure. For v3 informs Argos is the authoritative engine: configure the
receiver's engine ID on the device as the engine ID shown on the SNMP traps page (often called the
remote engine ID of the trap host or user). Argos answers an inform only after it authenticated it,
and never with more bytes than it received.

To try the listener from a Linux host with net-snmp (not from the Argos host itself, or the source
is rewritten):

```sh
# v2c linkDown trap for interface 2
snmptrap -v 2c -c '<community>' <argos-host>:162 '' 1.3.6.1.6.3.1.1.5.3   1.3.6.1.2.1.2.2.1.1.2 i 2
# v3 inform with Argos's engine ID
snmpinform -v 3 -e <engine ID from the SNMP traps page> -u <user> -l authPriv   -a SHA-256 -A '<auth password>' -x AES -X '<privacy password>' <argos-host>:162 ''   1.3.6.1.6.3.1.1.5.1
```

The test device must be one that Argos polls, or the trap shows as unmatched.

### Limits and privacy

- Before decoding: at most 20 datagrams per second per source (burst 200) and 1,000 per second in
  total (burst 5,000); datagrams over 16 KiB are dropped. After decoding: at most 128 varbinds,
  values cut at 1 KiB and 16 KiB in total.
- The same trap from the same device with the same varbinds within 60 seconds is stored once at
  once, then as one summary row with the repeat count at the end of the window.
- Varbind values are masked before storage by default (Administration > Network > SNMP traps,
  privacy); values a trap definition marks sensitive are always stored as `****`.
- Severities come from the trap definitions (built-in, and YAML files in `/data/ndm/traps` of the
  server volume); the SNMP traps page can override a severity or ignore a trap.
- `argos_ndm_traps_total{result}` on the management port counts every datagram by result
  (`accepted`, `rate_limited`, `too_big`, `auth_failed`, `unknown_community`, `malformed`,
  `queue_full`, `store_failed`, `deduplicated`).
