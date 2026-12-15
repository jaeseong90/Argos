# Install and upgrade the Argos agent on a Linux host

The Argos server serves the Java agent of its own version. On the host of a Java application you
download it with `wget`, run the included `install.sh` once as root, add one JVM option and restart
the application. Upgrades and rollbacks use the same script. The manual steps behind it are in
[docs/install/compose.md section 9](compose.md#9-connect-the-first-agent); every agent setting is in
[docs/agent-config.md](../agent-config.md).

## 1. Before you start

- An agent token for the application. Issue it on the Argos host (it is shown once):

  ```sh
  sudo ./argos-compose.sh token create --app order-api --env prod
  ```

- The application host: Linux, root through `sudo`, `wget` (or `curl`), `tar`, and the `java` of the
  application (Java 8 update 252 or later, 11, 17, 21 or 25). It must reach the Argos host on port
  `9100/tcp` (agents) and, for the download, `443/tcp`.
- The Argos server certificate must name the address the agent connects to. If the application's
  JVM does not trust the CA that issued it (a company CA, or the self-signed certificate of an
  evaluation installation), copy that CA certificate (PEM) to the application host; `install.sh`
  takes it with `--ca-file`.

## 2. Download and check

```sh
wget https://argos.example.com/downloads/argos-agent.tar.gz
echo '<tarball SHA-256>  argos-agent.tar.gz' | sha256sum -c -
tar xzf argos-agent.tar.gz
```

Download over HTTPS only. Before you unpack the file, compare it with the SHA-256 the server states
to signed-in users: **Admin > Applications > Install the agent** shows the three lines above with
the value filled in (the API `GET /api/v1/about` has it as `agent_download.tarball_sha256`, and the
jar's as `agent_download.jar_sha256`). `sha256sum -c` prints `argos-agent.tar.gz: OK`; anything else
means the file is not the one the server serves: delete it and download it again. The value does not
come with the file, so a file changed on the way does not pass.

| Path on the Argos server | Content |
|---|---|
| `/downloads/argos-agent.tar.gz` | `argos-agent/`: `argos-agent-<version>.jar`, `install.sh`, `argos-agent.yml.example`, `README` |
| `/downloads/argos-agent.jar` | the jar alone (for a container image or a configuration management tool) |

Both are public, like the web UI's own files: the agent carries no configuration and no secret, and
the agent token stays the credential of every agent. They are always the agent of the server's
version. With a self-signed evaluation certificate, give `wget` the copied certificate:
`wget --ca-certificate=argos-ca.crt https://<host>/downloads/argos-agent.tar.gz`. Do not download
the agent over plain HTTP (for example from port `8080` without the HTTPS proxy): anyone on the way
could hand you another jar, and the SHA-256 check helps only when you read the value over HTTPS.

## 3. Install

```sh
sudo ./argos-agent/install.sh --app order-api --env prod --user app --server argos.example.com:9100
```

| Option | Meaning |
|---|---|
| `--app NAME` | application name (`app.name`, 1 to 64 characters `A-Z a-z 0-9 . _ -`), the one of the token |
| `--env ENV` | environment (`app.env`, at most 32 characters); default `prod` |
| `--user USER` | the user that runs the application; the agent's files belong to it |
| `--server HOST:PORT` | the Argos server's gRPC address (port `9100` when left out) |
| `--dir DIR` | installation directory, default `/opt/argos-agent` |
| `--ca-file FILE` | CA certificate(s) of the server certificate, when the JVM does not trust it |
| `--token-file FILE` | copy the token from a file instead of typing it |
| `--java PATH` | the `java` for the pre-flight check (default: `java` on the `PATH`) |
| `--skip-check` | do not run the pre-flight check |
| `--jar-sha256 HEX` | install the jar only when its SHA-256 is `HEX` (`agent_download.jar_sha256`; the install guide fills it in). A jar that differs stops with exit code `1` before anything is changed |

The script asks for the agent token (the input is hidden; a token can also come on standard input,
`sudo ./argos-agent/install.sh ... < token.txt`). It never takes the token as an argument: that
would show it in the process list and the shell history. It then:

1. creates the directory (`0750`) with `logs/` (`0700`), owned by `--user`;
2. installs the jar as `versions/<version>/argos-agent.jar` and points the link `argos-agent.jar` to
   it;
3. writes the token to `token` (`0600`) and `argos-agent.yml` (`0640`), with two-space indentation:

   ```yaml
   server:
     address: "argos.example.com:9100"
     token-file: "/opt/argos-agent/token"
   app:
     name: "order-api"
     env: "prod"
   log:
     dir: "/opt/argos-agent/logs"
   ```

   `argos-agent.yml` is written only when it does not exist; your edits are never overwritten;
4. runs the pre-flight check `java -jar argos-agent.jar --check` as `--user`, so that the file
   permissions are tested the way the application will use them, and shows its table
   ([docs/agent-config.md, "Pre-flight check"](../agent-config.md#pre-flight-check---check));
5. prints the JVM option to add.

Exit codes: `0` done; `1` a step failed, or the pre-flight check reported `FAIL` (the files are in
place: fix the cause, for example the firewall to port 9100 or the CA file, and run the same command
again); `2` a usage error or a missing prerequisite (nothing was changed).

## 4. Start the application with the agent

Add this option to the JVM of the application and restart it:

```sh
-javaagent:/opt/argos-agent/argos-agent.jar=config=/opt/argos-agent/argos-agent.yml
```

| Started by | Where the option goes |
|---|---|
| `java -jar` | `java -javaagent:/opt/argos-agent/argos-agent.jar=config=/opt/argos-agent/argos-agent.yml -jar app.jar` |
| a Jenkinsfile | in the `sh 'java ... -jar app.jar'` step, or `environment { JAVA_TOOL_OPTIONS = '-javaagent:...' }` of the stage that starts it |
| Tomcat | `CATALINA_OPTS="$CATALINA_OPTS -javaagent:..."` in `$CATALINA_BASE/bin/setenv.sh` |
| systemd | `sudo systemctl edit <unit>`, then `[Service]` and `Environment="JAVA_TOOL_OPTIONS=-javaagent:..."`, and `sudo systemctl restart <unit>` |

The agent log `/opt/argos-agent/logs/argos-agent.log` reports `collector session established`.

## 5. Upgrade

Upgrade the Argos server first; it accepts agents of its own minor version and the two before it.
Then, on each application host, download the tarball of the new server version and run the script
again without options:

```sh
wget https://argos.example.com/downloads/argos-agent.tar.gz
echo '<tarball SHA-256>  argos-agent.tar.gz' | sha256sum -c -
tar xzf argos-agent.tar.gz
sudo ./argos-agent/install.sh --jar-sha256 <jar SHA-256>
```

The install guide shows these lines with the values of the upgraded server (section 2).

It keeps `argos-agent.yml` and the token, installs the new jar as `versions/<new version>/` and
replaces the link `argos-agent.jar` atomically (rename). A jar that a running JVM has open is never
written or deleted: overwriting it in place can crash that JVM. Running applications therefore keep
their version until their next restart; restart them in your usual maintenance window. The script
keeps the last 3 versions and any version a running JVM still uses.

```sh
sudo ./argos-agent/install.sh --status     # active and installed versions, JVMs that run an older one
sudo ./argos-agent/install.sh --rollback   # back to the version installed before the active one
```

`--status` finds the running JVMs through `/proc` (the `-javaagent` option on the command line or in
`JAVA_TOOL_OPTIONS`, and the jar they have open). A rollback also applies at the next restart. An
agent installed by hand (a regular `argos-agent.jar` file) is moved under `versions/` by the first
run of the script, without touching the file a running JVM has open.

## 6. Other hosts

The script is for Linux. On other systems, and in container images, use the jar
(`/downloads/argos-agent.jar`) and the manual steps of
[docs/install/compose.md section 9](compose.md#9-connect-the-first-agent): the same files, modes and
JVM option.
