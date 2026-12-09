-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V036: network device discovery and the default inhibition rules of network
-- device monitoring (ADR-0011 C-307 (5), (8); docs/24 sections 7, 10; SEC-122). Rules of V001 apply.
--
-- ndm_discovery_ranges: an administrator's discovery range set. Off unless one exists and is enabled.
--   cidrs           IPv4 ranges only, each /20 or narrower, at most 50 per row; the server also caps
--                   the addresses of all ranges at 65,536
--   excludes        addresses or ranges never probed (at most 1,000); network and broadcast addresses
--                   of each range are always excluded
--   public_ranges   the administrator confirmed ranges outside private address space
--   pps             probes per second, 1 to 500 (default 50)
--   interval_hours  the schedule, 1 to 8760 hours (default 24); NULL: manual runs only
--   credential_ids  the credentials to try (at most 5, in order); empty: those whose scope contains
--                   the address, by priority
--   auto_monitor    found devices are registered and polled (default true)
--   namespace       the namespace of registered devices
-- ndm_discovery_runs: one run (manual or scheduled); one runs at a time.
-- ndm_discovery_results: one row per answering address of a run (and the missing devices), kept
--   90 days. sys_descr is device text (shown as untrusted text).
--
-- Default inhibition rules (docs/24 section 10): fixed ids so that the insert is idempotent; an
-- administrator may change or disable them. They match the rule label ndm=<key> of the network
-- templates (NetworkTemplates).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.ndm_discovery_ranges (
  id              UUID          PRIMARY KEY,
  name            VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  cidrs           CIDR[]        NOT NULL CHECK (cardinality(cidrs) BETWEEN 1 AND 50),
  excludes        CIDR[]        NOT NULL DEFAULT '{}' CHECK (cardinality(excludes) <= 1000),
  public_ranges   BOOLEAN       NOT NULL DEFAULT FALSE,
  pps             INT           NOT NULL DEFAULT 50 CHECK (pps BETWEEN 1 AND 500),
  port            INT           NOT NULL DEFAULT 161 CHECK (port BETWEEN 1 AND 65535),
  interval_hours  INT           CHECK (interval_hours IS NULL OR interval_hours BETWEEN 1 AND 8760),
  credential_ids  UUID[]        NOT NULL DEFAULT '{}' CHECK (cardinality(credential_ids) <= 5),
  auto_monitor    BOOLEAN       NOT NULL DEFAULT TRUE,
  namespace       VARCHAR(64)   NOT NULL DEFAULT 'default'
                  CHECK (namespace ~ '^[a-z0-9][a-z0-9_.-]{0,63}$'),
  enabled         BOOLEAN       NOT NULL DEFAULT TRUE,
  last_run_at     TIMESTAMPTZ,
  next_run_at     TIMESTAMPTZ,
  created_by      UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by      UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_ndm_discovery_ranges_name
  ON argos.ndm_discovery_ranges (lower(name));

CREATE TABLE IF NOT EXISTS argos.ndm_discovery_runs (
  id            UUID          PRIMARY KEY,
  range_id      UUID          NOT NULL REFERENCES argos.ndm_discovery_ranges(id) ON DELETE CASCADE,
  trigger       VARCHAR(16)   NOT NULL CHECK (trigger IN ('manual', 'schedule')),
  status        VARCHAR(16)   NOT NULL CHECK (status IN ('running', 'done', 'failed', 'cancelled')),
  addresses     INT           NOT NULL DEFAULT 0,
  probed        INT           NOT NULL DEFAULT 0,
  found         INT           NOT NULL DEFAULT 0,
  new_devices   INT           NOT NULL DEFAULT 0,
  missing       INT           NOT NULL DEFAULT 0,
  reason        VARCHAR(64),
  started_by    UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  started_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
  finished_at   TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS ix_ndm_discovery_runs_range
  ON argos.ndm_discovery_runs (range_id, started_at DESC);

CREATE TABLE IF NOT EXISTS argos.ndm_discovery_results (
  run_id          UUID          NOT NULL REFERENCES argos.ndm_discovery_runs(id) ON DELETE CASCADE,
  address         INET          NOT NULL,
  outcome         VARCHAR(16)   NOT NULL CHECK (outcome IN ('new', 'known', 'duplicate', 'missing')),
  sys_object_id   VARCHAR(512),
  sys_name        VARCHAR(255),
  sys_descr       VARCHAR(1024),
  engine_id       VARCHAR(64),
  credential_id   UUID,
  device_id       UUID,
  seen_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (run_id, address)
);

CREATE INDEX IF NOT EXISTS ix_ndm_discovery_results_seen ON argos.ndm_discovery_results (seen_at);

ALTER TABLE argos.ndm_devices DROP CONSTRAINT IF EXISTS ndm_devices_discovery_range_fk;
ALTER TABLE argos.ndm_devices ADD CONSTRAINT ndm_devices_discovery_range_fk
  FOREIGN KEY (discovery_range_id) REFERENCES argos.ndm_discovery_ranges(id) ON DELETE SET NULL;

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_discovery_ranges TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_discovery_runs TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_discovery_results TO argos_app;
GRANT SELECT ON argos.ndm_discovery_ranges TO argos_backup;
GRANT SELECT ON argos.ndm_discovery_runs TO argos_backup;
GRANT SELECT ON argos.ndm_discovery_results TO argos_backup;

INSERT INTO argos.inhibition_rules (id, name, enabled, spec) VALUES
  ('6e646d00-0000-4000-8000-000000000001', 'Network device down inhibits its other alerts', TRUE,
   '{"name": "Network device down inhibits its other alerts", "enabled": true,
     "source": [{"label": "ndm", "op": "=", "value": "device_down"}],
     "target": [{"label": "ndm", "op": "!=", "value": "device_down"}],
     "equal": ["device"]}'::jsonb),
  ('6e646d00-0000-4000-8000-000000000002', 'Network link down inhibits its interface alerts', TRUE,
   '{"name": "Network link down inhibits its interface alerts", "enabled": true,
     "source": [{"label": "ndm", "op": "=", "value": "link_down"}],
     "target": [{"label": "ndm", "op": "in",
                 "values": ["bandwidth", "errors", "discards", "speed_degraded"]}],
     "equal": ["device", "interface"]}'::jsonb),
  ('6e646d00-0000-4000-8000-000000000003', 'SNMP not answering inhibits health and interface alerts', TRUE,
   '{"name": "SNMP not answering inhibits health and interface alerts", "enabled": true,
     "source": [{"label": "ndm", "op": "=", "value": "snmp_unresponsive"}],
     "target": [{"label": "ndm", "op": "in",
                 "values": ["cpu", "memory", "hardware", "link_down", "flaps", "bandwidth", "errors",
                            "discards", "speed_degraded", "bgp_peer_down", "ha", "ups"]}],
     "equal": ["device"]}'::jsonb),
  -- Topology (docs/24 section 10, PD-4): this fixed id makes the engine also require that the
  -- target's device depends on the source's device (administrator dependencies, at most 8 levels).
  ('6e646d00-0000-4000-8000-000000000004', 'Upstream network device down inhibits dependent devices', TRUE,
   '{"name": "Upstream network device down inhibits dependent devices", "enabled": true,
     "source": [{"label": "ndm", "op": "=", "value": "device_down"}],
     "target": [{"label": "ndm", "op": "in", "values": ["device_down", "snmp_unresponsive"]}],
     "equal": []}'::jsonb)
ON CONFLICT (id) DO NOTHING;
