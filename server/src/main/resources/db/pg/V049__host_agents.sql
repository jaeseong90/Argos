-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V049: the host agent (docs/27 section 3.3, ADR-0011 C-336; 06 SEC-142,
-- SEC-143; 02 data classification). Rules of V001 apply: never edited once released, explicit grants
-- for every new table.
--
-- host_tokens: the tokens host agents send on the OTLP intake of the collector port ("authorization:
--   Bearer argos_h_<43 base64url>"), separate from the agent tokens of agent_tokens: an agent token
--   is refused there and a host token is refused by the agent service. Issued by an administrator.
--   name          the administrator's label (for example the environment or the host group), text
--   token_hash    SHA-256 hex of the token: the token itself is never stored, logged or returned
--                 after the issuance response (SEC-02 rules of agent_tokens)
--   token_prefix  argos_h_ and the next 8 characters, the only part shown or logged
--   expires_at    NULL = no expiry; a token past it authenticates no more (no sweep needed)
--   revoked_at    set once by a revocation; the collector refuses the token within 5 s
--                 (HostTokenRevocationWatcher, every 2 s, the revocations of the last 5 minutes)
--   last_used_at  the last accepted OTLP call, written at most once a minute per token
--
-- host_agents: one row per host entity that reported through a host agent at least once.
--   entity_id     the host entity (entities.entity_id; the row stays when the entity is merged
--                 away: the server rewrites it at the next report)
--   host_name     the normalised host name of the last report (host.name)
--   token_id      the host token of the last report
--   first_report, last_report  first and last accepted report (last_report is written at most
--                 every 30 s; the server keeps the exact time in memory)
--   agent_version the collector's version (service.version of the report, or the template's)
--   os            os.description or os.type of the report
--   state         active: the server writes host_agent_up every 15 s (1 when the last report is
--                 within 60 s, else 0); retired: an administrator retired the host, nothing is
--                 written for it any more; a report of a retired host makes it active again
--   retired_at, retired_by  the retirement
--   nginx         the nginx status endpoints (label "host:port") this host ever reported, with the
--                 time of their last points (JSON object label -> ISO-8601 instant): the server
--                 writes nginx_up for them while the host agent reports
--
-- Default inhibition rule (docs/27 section 2.3): a host that stops reporting (host_down) inhibits
-- the other host, EC2 and nginx alerts of the same host. Fixed id so that the insert is idempotent;
-- an administrator may change or disable it. It matches the rule label infra=<key> of the host and
-- EC2 templates (HostTemplates, AwsTemplates).
--
-- Personal data: none. Host names, mount points, interface and process names are operational
-- metadata (02 classification). Process command lines, arguments, owners and pids are never stored
-- (SEC-143): there is no column for them.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.host_tokens (
  id            UUID          PRIMARY KEY,
  name          VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  token_hash    CHAR(64)      NOT NULL UNIQUE,
  token_prefix  CHAR(16)      NOT NULL,
  created_by    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  expires_at    TIMESTAMPTZ,
  revoked_at    TIMESTAMPTZ,
  revoked_by    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  revoke_reason VARCHAR(512),
  last_used_at  TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS ix_host_tokens_revoked ON argos.host_tokens (revoked_at)
  WHERE revoked_at IS NOT NULL;

CREATE TABLE IF NOT EXISTS argos.host_agents (
  entity_id     BIGINT        PRIMARY KEY,
  host_name     VARCHAR(255)  NOT NULL CHECK (char_length(host_name) BETWEEN 1 AND 255),
  token_id      UUID          REFERENCES argos.host_tokens(id) ON DELETE SET NULL,
  first_report  TIMESTAMPTZ   NOT NULL,
  last_report   TIMESTAMPTZ   NOT NULL,
  agent_version VARCHAR(64),
  os            VARCHAR(128),
  state         VARCHAR(8)    NOT NULL DEFAULT 'active' CHECK (state IN ('active', 'retired')),
  retired_at    TIMESTAMPTZ,
  retired_by    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  nginx         JSONB         NOT NULL DEFAULT '{}'::jsonb
);

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_tokens TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.host_agents TO argos_app;
GRANT SELECT ON argos.host_tokens TO argos_backup;
GRANT SELECT ON argos.host_agents TO argos_backup;

INSERT INTO argos.inhibition_rules (id, name, enabled, spec) VALUES
  ('686f7374-0000-4000-8000-000000000001', 'Host not reporting inhibits its other alerts', TRUE,
   '{"name": "Host not reporting inhibits its other alerts", "enabled": true,
     "source": [{"label": "infra", "op": "=", "value": "host_down"}],
     "target": [{"label": "infra", "op": "in",
                 "values": ["host_cpu", "host_memory", "host_disk_full", "host_inodes", "host_swap",
                            "host_load", "host_process_missing", "host_network_errors",
                            "nginx_down", "nginx_dropped_connections",
                            "ec2_status_check_failed", "ec2_not_running", "ec2_scheduled_event",
                            "ec2_cpu", "ec2_cpu_credit"]}],
     "equal": ["host"]}'::jsonb)
ON CONFLICT (id) DO NOTHING;
