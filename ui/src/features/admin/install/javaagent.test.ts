// SPDX-License-Identifier: Apache-2.0
//
// Install snippets (05 §2.11-7, docs/agent-config.md): the collector address from the server's
// public address when the token answer has one (ADR-0010 C-231 (9)), else the browser's host and
// port 9100; the yml carries the token file path, never a token; names that need quoting are
// quoted in both forms; the --check command reads the same yml.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A27' }, { type: 'req', description: 'C-339' }
import { describe, expect, it } from 'vitest';

import {
  agentYaml,
  checkCommand,
  collectorAddress,
  downloadCommands,
  downloadUrl,
  installCommand,
  javaagentLine,
  javaagentOptions,
  plainHttp,
  shellWord,
  statusCommands,
  TOKEN_FILE,
  upgradeCommands,
  yamlScalar,
} from './javaagent';

describe('install snippets (05 §2.11-7)', () => {
  it('uses argos.collector.public-address when known, else host:9100', () => {
    expect(collectorAddress('argos.example', null)).toBe('argos.example:9100');
    expect(collectorAddress('argos.example', '  collector.corp:443 ')).toBe('collector.corp:443');
    expect(collectorAddress('h', '')).toBe('h:9100');
    expect(javaagentOptions('order-api', 'prod', 'h', 'c.corp:9443')).toContain(
      '-Dargos.server.address=c.corp:9443',
    );
  });

  it('writes argos-agent.yml with name, env, address and the token file, never a token', () => {
    expect(agentYaml('order-api', 'prod', 'argos.example')).toBe(
      [
        'server:',
        '  address: argos.example:9100',
        `  token-file: ${TOKEN_FILE}`,
        'app:',
        '  name: order-api',
        '  env: prod',
      ].join('\n'),
    );
    expect(agentYaml('a', 'b', 'h', 'collector:9100')).toContain('  address: collector:9100');
    expect(agentYaml('a', 'b', '[::1]')).toContain('  address: "[::1]:9100"');
    expect(agentYaml('a', 'b')).not.toMatch(/argos_[A-Za-z0-9_-]{8,}/);
  });

  it('quotes YAML values that are not plain-safe', () => {
    expect(yamlScalar('order "api" #1')).toBe('"order \\"api\\" #1"');
    expect(yamlScalar('true')).toBe('"true"');
    expect(yamlScalar('a\\b')).toBe('"a\\\\b"');
    expect(yamlScalar('host:')).toBe('"host:"');
    expect(yamlScalar('order-api.v2')).toBe('order-api.v2');
  });

  it('points -javaagent and --check at the same argos-agent.yml', () => {
    expect(javaagentLine()).toBe(
      '-javaagent:/opt/argos-agent/argos-agent.jar=config=/opt/argos-agent/argos-agent.yml',
    );
    expect(checkCommand()).toBe(
      'java -jar /opt/argos-agent/argos-agent.jar --check --config /opt/argos-agent/argos-agent.yml',
    );
  });

  it('downloads the agent from this server and installs it with install.sh (ADR-0010 C-273)', () => {
    expect(downloadUrl('https://argos.example.com')).toBe(
      'https://argos.example.com/downloads/argos-agent.tar.gz',
    );
    expect(downloadUrl('http://10.0.0.5:8080/')).toBe(
      'http://10.0.0.5:8080/downloads/argos-agent.tar.gz',
    );
    expect(downloadCommands('https://argos.example.com')).toBe(
      'wget https://argos.example.com/downloads/argos-agent.tar.gz\ntar xzf argos-agent.tar.gz',
    );
    expect(installCommand('order-api', 'prod', 'argos.example.com')).toBe(
      'sudo ./argos-agent/install.sh --app order-api --env prod --user <app-user> --server argos.example.com:9100',
    );
    // The server's public collector address wins over the browser's host.
    expect(installCommand('a', 'b', 'h', 'collector.corp:443')).toContain(
      '--server collector.corp:443',
    );
    // The token is never part of the command: install.sh asks for it.
    expect(installCommand('a', 'b', 'h')).not.toMatch(/--token|argos_[A-Za-z0-9_-]{8,}/);
  });

  it('quotes shell words that are not plain-safe', () => {
    expect(shellWord('order-api.v2')).toBe('order-api.v2');
    expect(shellWord('order api')).toBe("'order api'");
    expect(shellWord("it's")).toBe("'it'\\''s'");
    expect(shellWord('$(rm -rf /)')).toBe("'$(rm -rf /)'");
    expect(installCommand('my app', 'prod', 'h')).toContain("--app 'my app'");
  });

  it('upgrades with the same download and the script without options; status and rollback', () => {
    expect(upgradeCommands('https://a.example')).toBe(
      'wget https://a.example/downloads/argos-agent.tar.gz\ntar xzf argos-agent.tar.gz\nsudo ./argos-agent/install.sh',
    );
    expect(statusCommands()).toBe(
      'sudo ./argos-agent/install.sh --status\nsudo ./argos-agent/install.sh --rollback',
    );
  });
});

describe('T-UI-652 checked downloads (ADR-0011 C-339 (7))', () => {
  const TGZ = 'a'.repeat(64);
  const JAR = '0123456789abcdef'.repeat(4);

  it('checks the tarball against the published SHA-256 before unpacking it', () => {
    expect(downloadCommands('https://argos.example.com', TGZ)).toBe(
      [
        'wget https://argos.example.com/downloads/argos-agent.tar.gz',
        `echo '${TGZ}  argos-agent.tar.gz' | sha256sum -c -`,
        'tar xzf argos-agent.tar.gz',
      ].join('\n'),
    );
  });

  it('passes the published jar SHA-256 to install.sh on install and upgrade', () => {
    expect(installCommand('order-api', 'prod', 'argos.example.com', null, JAR)).toBe(
      `sudo ./argos-agent/install.sh --app order-api --env prod --user <app-user> --server argos.example.com:9100 --jar-sha256 ${JAR}`,
    );
    expect(upgradeCommands('https://a.example', { tarball: TGZ, jar: JAR })).toBe(
      [
        'wget https://a.example/downloads/argos-agent.tar.gz',
        `echo '${TGZ}  argos-agent.tar.gz' | sha256sum -c -`,
        'tar xzf argos-agent.tar.gz',
        `sudo ./argos-agent/install.sh --jar-sha256 ${JAR}`,
      ].join('\n'),
    );
  });

  it('never puts a value that is not a SHA-256 into a command', () => {
    const injected = `${'a'.repeat(63)}'; rm -rf /; echo '`;
    expect(downloadCommands('https://a.example', injected)).not.toContain('sha256sum');
    expect(installCommand('a', 'b', 'h', null, 'ABC')).not.toContain('--jar-sha256');
  });

  it('knows a page opened over plain HTTP', () => {
    expect(plainHttp('http://10.0.0.5:8080')).toBe(true);
    expect(plainHttp('https://argos.example.com')).toBe(false);
  });
});
