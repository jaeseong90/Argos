-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V034: network device monitoring, devices and SNMP credentials (ADR-0011
-- C-307, docs/24 sections 3.3, 5.6, 9.4; 02 data classification NDM rows, 06 SEC-120 to SEC-124).
-- Rules of V001 apply: never edited once released, explicit grants for every new table.
--
-- Entity catalog (V028, V029): the kinds network_device and network_interface (C-307 (7)) and the
-- relations interface_of, connected_to and depends_on. network_interface is 17 characters: the kind
-- columns grow from 16 to 32.
--
-- ndm_credentials: SNMP credentials, kept apart from the devices (several devices share one).
--   id                UUID v4 (the API id; the row id of the envelopes' AAD)
--   name              operator text, 1 to 64 characters, unique ignoring case
--   version           v2c or v3 (v1 polling is not supported; v1 traps use a v2c community row)
--   usage_poll        the credential may be sent to devices when polling
--   usage_trap        the credential authenticates received traps (NDM-TRAP)
--   community_enc     v2c community as a master key envelope (SecretField NDM_COMMUNITY, AAD
--                     ndm_credentials:community_enc:<id>); write-only in the API (SEC-120)
--   v3_user           v3 user name (plain, 1 to 32 characters)
--   auth_protocol     md5, sha1, sha224, sha256, sha384 or sha512 (docs/24 section 3.2)
--   auth_key_enc      v3 authentication passphrase envelope (SecretField NDM_AUTH_KEY)
--   priv_protocol     des, aes128, aes192-blumenthal, aes256-blumenthal, aes192-cisco or
--                     aes256-cisco; NULL is authNoPriv (noAuthNoPriv is not supported)
--   priv_key_enc      v3 privacy passphrase envelope (SecretField NDM_PRIV_KEY)
--   context_name      v3 context name or NULL
--   scope_cidrs       required: the only address ranges the credential is ever sent to (1 to 32)
--   priority          automatic selection order (lower first; docs/24 section 3.3)
--
-- ndm_devices: one polled device, at most 5,000 (server limit). Only these addresses (and the
--   discovery ranges of V036) receive SNMP or TCP probes (SEC-122).
--   id                UUID v4
--   entity_id         the NETWORK_DEVICE entity (EntityIds.of(network_device, identity_key))
--   identity_key      <namespace>/<address>[:port] (IPv6 in RFC 5952 form; docs/24 section 5.6)
--   namespace         lower-case label, default 'default' (docs/24 AS-3)
--   address, port     management address (an IP literal, never a host name; AS-6) and UDP port
--   display_name      operator text or the address; the reserved tag device
--   credential_id     the pinned credential, or NULL for automatic selection by scope and priority
--   credential_learnt the credential automatic selection found to work (NULL until then)
--   profile_pin       a pinned profile name, or NULL (docs/24 section 4.2 rule 1)
--   items             per item id: {"enabled": bool, "interval_seconds": int}; others use defaults
--   ping              {"method": "auto"|"tcp"|"off", "tcp_ports": [int, ...]} (C-307 (13) PD-7: no
--                     ICMP in v1; auto is SNMP-only until ICMP exists)
--   interface_rules   operator rules of docs/24 section 5.6: include/exclude by ifType, ifName and
--                     ifAlias pattern, and the metric groups (core, extended)
--   tags              operator tags of the entity (at most 32)
--   enabled           whether the runner polls it
--   source            manual, csv or discovery
--   pinned            a discovered device the operator keeps (no inactive or delete by discovery)
--   discovery_range_id the discovery range that found it (V036), or NULL
--   sys_object_id, sys_name, sys_descr, sys_contact, sys_location, vendor, model, os_version,
--   serial            the last inventory; sys_contact is NULL unless the privacy mode collects it,
--                     sys_location is masked by default (docs/24 section 14)
--   engine_id, engine_boots, engine_time_at
--                     the v3 authoritative engine (hex) learnt by discovery reports
--   profile_name, profile_version
--                     the selected profile
--   counter_bits      64 or 32: the interface counters the device has (docs/24 section 6.3 rule 1)
--   state             unknown, up, unresponsive (SNMP only: ping answers), down
--   state_since, last_poll_at, last_inventory_at
--   missing_count, inactive_since
--                     discovery lifecycle (docs/24 section 7)
--
-- Personal data: sys_contact (not collected by default), sys_location (masked by default).

SET search_path TO argos, public;

ALTER TABLE argos.entities DROP CONSTRAINT IF EXISTS entities_kind_check;
ALTER TABLE argos.entities ALTER COLUMN kind TYPE VARCHAR(32);
ALTER TABLE argos.entities ADD CONSTRAINT entities_kind_check
  CHECK (kind IN ('service', 'instance', 'host', 'database', 'network_device', 'network_interface'));

ALTER TABLE argos.entity_aliases DROP CONSTRAINT IF EXISTS entity_aliases_kind_check;
ALTER TABLE argos.entity_aliases ALTER COLUMN kind TYPE VARCHAR(32);
ALTER TABLE argos.entity_aliases ADD CONSTRAINT entity_aliases_kind_check
  CHECK (kind IN ('service', 'instance', 'host', 'database', 'network_device', 'network_interface'));

ALTER TABLE argos.entity_relations DROP CONSTRAINT IF EXISTS entity_relations_rel_check;
ALTER TABLE argos.entity_relations ADD CONSTRAINT entity_relations_rel_check
  CHECK (rel IN ('instance_of', 'runs_on', 'uses', 'hosted_on', 'calls', 'member_of',
                 'interface_of', 'connected_to', 'depends_on'));

ALTER TABLE argos.metric_series DROP CONSTRAINT IF EXISTS metric_series_entity_kind_check;
ALTER TABLE argos.metric_series ALTER COLUMN entity_kind TYPE VARCHAR(32);
ALTER TABLE argos.metric_series ADD CONSTRAINT metric_series_entity_kind_check
  CHECK (entity_kind IN ('service', 'instance', 'host', 'database', 'network_device',
                         'network_interface'));

CREATE TABLE IF NOT EXISTS argos.ndm_credentials (
  id              UUID          PRIMARY KEY,
  name            VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  version         VARCHAR(4)    NOT NULL CHECK (version IN ('v2c', 'v3')),
  usage_poll      BOOLEAN       NOT NULL DEFAULT TRUE,
  usage_trap      BOOLEAN       NOT NULL DEFAULT FALSE,
  community_enc   BYTEA,
  v3_user         VARCHAR(32)   CHECK (v3_user IS NULL OR char_length(v3_user) BETWEEN 1 AND 32),
  auth_protocol   VARCHAR(8)
                  CHECK (auth_protocol IN ('md5', 'sha1', 'sha224', 'sha256', 'sha384', 'sha512')),
  auth_key_enc    BYTEA,
  priv_protocol   VARCHAR(20)
                  CHECK (priv_protocol IN ('des', 'aes128', 'aes192-blumenthal', 'aes256-blumenthal',
                                           'aes192-cisco', 'aes256-cisco')),
  priv_key_enc    BYTEA,
  context_name    VARCHAR(32),
  scope_cidrs     CIDR[]        NOT NULL
                  CHECK (cardinality(scope_cidrs) BETWEEN 1 AND 32),
  priority        INT           NOT NULL DEFAULT 100 CHECK (priority BETWEEN 0 AND 10000),
  created_by      UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by      UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
  CHECK (usage_poll OR usage_trap),
  CHECK (version <> 'v2c'
         OR (community_enc IS NOT NULL AND v3_user IS NULL AND auth_protocol IS NULL
             AND auth_key_enc IS NULL AND priv_protocol IS NULL AND priv_key_enc IS NULL
             AND context_name IS NULL)),
  CHECK (version <> 'v3'
         OR (community_enc IS NULL AND v3_user IS NOT NULL AND auth_protocol IS NOT NULL
             AND auth_key_enc IS NOT NULL)),
  CHECK ((priv_protocol IS NULL) = (priv_key_enc IS NULL))
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_ndm_credentials_name_lower
  ON argos.ndm_credentials (lower(name));

CREATE TABLE IF NOT EXISTS argos.ndm_devices (
  id                  UUID          PRIMARY KEY,
  entity_id           BIGINT        NOT NULL,
  identity_key        VARCHAR(160)  NOT NULL,
  namespace           VARCHAR(64)   NOT NULL DEFAULT 'default'
                      CHECK (namespace ~ '^[a-z0-9][a-z0-9_.-]{0,63}$'),
  address             INET          NOT NULL
                      CHECK (masklen(address) = CASE family(address) WHEN 4 THEN 32 ELSE 128 END),
  port                INT           NOT NULL DEFAULT 161 CHECK (port BETWEEN 1 AND 65535),
  display_name        VARCHAR(255)  NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 255),
  credential_id       UUID          REFERENCES argos.ndm_credentials(id) ON DELETE RESTRICT,
  credential_learnt   UUID          REFERENCES argos.ndm_credentials(id) ON DELETE SET NULL,
  profile_pin         VARCHAR(64),
  items               JSONB         NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(items) = 'object'),
  ping                JSONB         NOT NULL DEFAULT '{"method": "auto", "tcp_ports": []}'::jsonb
                      CHECK (jsonb_typeof(ping) = 'object'),
  interface_rules     JSONB         NOT NULL DEFAULT '{}'::jsonb
                      CHECK (jsonb_typeof(interface_rules) = 'object'),
  tags                JSONB         NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(tags) = 'object'),
  enabled             BOOLEAN       NOT NULL DEFAULT TRUE,
  source              VARCHAR(16)   NOT NULL DEFAULT 'manual'
                      CHECK (source IN ('manual', 'csv', 'discovery')),
  pinned              BOOLEAN       NOT NULL DEFAULT FALSE,
  discovery_range_id  UUID,
  sys_object_id       VARCHAR(512),
  sys_name            VARCHAR(255),
  sys_descr           VARCHAR(1024),
  sys_contact         VARCHAR(255),
  sys_location        VARCHAR(255),
  vendor              VARCHAR(64),
  model               VARCHAR(128),
  os_version          VARCHAR(128),
  serial              VARCHAR(128),
  engine_id           VARCHAR(64)   CHECK (engine_id IS NULL OR engine_id ~ '^[0-9a-f]{10,64}$'),
  engine_boots        BIGINT,
  profile_name        VARCHAR(64),
  profile_version     INT,
  counter_bits        SMALLINT      CHECK (counter_bits IS NULL OR counter_bits IN (32, 64)),
  state               VARCHAR(16)   NOT NULL DEFAULT 'unknown'
                      CHECK (state IN ('unknown', 'up', 'unresponsive', 'down')),
  state_since         TIMESTAMPTZ,
  last_poll_at        TIMESTAMPTZ,
  last_inventory_at   TIMESTAMPTZ,
  missing_count       INT           NOT NULL DEFAULT 0,
  inactive_since      TIMESTAMPTZ,
  created_by          UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_by          UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
  UNIQUE (namespace, address, port)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_ndm_devices_identity ON argos.ndm_devices (identity_key);
CREATE UNIQUE INDEX IF NOT EXISTS ux_ndm_devices_entity ON argos.ndm_devices (entity_id);
-- Trap matching by engine ID (docs/24 section 8.4 step 1).
CREATE INDEX IF NOT EXISTS ix_ndm_devices_engine ON argos.ndm_devices (engine_id)
  WHERE engine_id IS NOT NULL;

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_credentials TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_devices TO argos_app;
GRANT SELECT ON argos.ndm_credentials TO argos_backup;
GRANT SELECT ON argos.ndm_devices TO argos_backup;
