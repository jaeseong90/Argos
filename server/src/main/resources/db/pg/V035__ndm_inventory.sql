-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V035: network device inventory (ADR-0011 C-307, docs/24 sections 5.6,
-- 6.4, 6.5, 9.4; 02 data classification NDM rows). Rules of V001 apply.
--
-- ndm_interfaces: every interface the last inventory saw (monitored or not), at most 4,096 monitored
--   and 16,384 rows per device (server limits).
--   basis             the identity basis fixed when first seen (docs/24 section 5.6): name:<ifName>,
--                     descr:<ifDescr> or idx:<ifIndex>; with the device identity it names the
--                     NETWORK_INTERFACE entity, so a renumbered ifIndex keeps the entity and history
--   if_index          the current ifIndex
--   entity_id         the NETWORK_INTERFACE entity when monitored, else NULL
--   if_name, if_descr IF-MIB text (collected device strings, shown as untrusted text)
--   if_alias          ifAlias, masked unless the privacy mode is plain (docs/24 section 14)
--   if_type, mac, speed (ifSpeed bit/s), high_speed (ifHighSpeed Mbit/s)
--   custom_speed_in, custom_speed_out
--                     operator speeds in bit/s (rule 6 of docs/24 section 6.3)
--   counter_bits      64 (ifHC*) or 32 (ifIn/OutOctets only)
--   monitored         whether metrics and the entity are produced; filter_reason says why not
--                     (software_loopback, null_name, never_up_admin_down, rule, cap)
--   monitor_override  the operator's decision (NULL = rules decide)
--   admin_status, oper_status
--                     the raw IF-MIB values; status the derived value of the docs/24 section 6.4 table
--   ever_up           the interface was up at least once (a link down alerts only then, section 6.5)
--   max_speed_30d, max_speed_at
--                     the highest speed seen while up in the last 30 days (speed degradation)
--   expected_speed    the operator's expected speed in bit/s, or NULL
--   last_change       ifLastChange (TimeTicks)
--   critical_auto, critical_override
--                     docs/24 section 6.5 (override NULL = automatic)
--   metric_groups     core or core,extended (NULL = the device default)
--
-- ndm_ip_addresses: the device's interface addresses (IP-MIB), for trap matching step 4.
-- ndm_hardware: ENTITY-MIB physical entities, at most 2,000 per device.
-- ndm_neighbors: LLDP and CDP neighbours; remote_port_desc is masked like ifAlias; rows not seen for
--   30 days are deleted.
-- ndm_dependencies: child device -> upstream device (admin) or an LLDP suggestion; the trigger refuses
--   cycles and chains deeper than 8 (docs/24 section 10, topology inhibition PD-4).
--
-- Personal data: if_alias and remote_port_desc (masked by default).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.ndm_interfaces (
  device_id         UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  basis             VARCHAR(300)  NOT NULL CHECK (char_length(basis) BETWEEN 1 AND 300),
  if_index          BIGINT        NOT NULL CHECK (if_index >= 0),
  entity_id         BIGINT,
  if_name           VARCHAR(255),
  if_descr          VARCHAR(255),
  if_alias          VARCHAR(255),
  if_type           INT,
  mac               VARCHAR(17),
  speed             BIGINT,
  high_speed        BIGINT,
  custom_speed_in   BIGINT        CHECK (custom_speed_in IS NULL OR custom_speed_in > 0),
  custom_speed_out  BIGINT        CHECK (custom_speed_out IS NULL OR custom_speed_out > 0),
  counter_bits      SMALLINT      CHECK (counter_bits IS NULL OR counter_bits IN (32, 64)),
  monitored         BOOLEAN       NOT NULL DEFAULT FALSE,
  monitor_override  BOOLEAN,
  filter_reason     VARCHAR(32),
  admin_status      SMALLINT,
  oper_status       SMALLINT,
  status            VARCHAR(16),
  ever_up           BOOLEAN       NOT NULL DEFAULT FALSE,
  max_speed_30d     BIGINT,
  max_speed_at      TIMESTAMPTZ,
  expected_speed    BIGINT        CHECK (expected_speed IS NULL OR expected_speed > 0),
  last_change       BIGINT,
  critical_auto     BOOLEAN       NOT NULL DEFAULT FALSE,
  critical_override BOOLEAN,
  metric_groups     VARCHAR(16)   CHECK (metric_groups IS NULL OR metric_groups IN ('core', 'core,extended')),
  first_seen        TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen         TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (device_id, basis)
);

CREATE INDEX IF NOT EXISTS ix_ndm_interfaces_entity ON argos.ndm_interfaces (entity_id)
  WHERE entity_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS argos.ndm_ip_addresses (
  device_id   UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  address     INET          NOT NULL,
  if_index    BIGINT,
  last_seen   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (device_id, address)
);

CREATE INDEX IF NOT EXISTS ix_ndm_ip_addresses_address ON argos.ndm_ip_addresses (address);

CREATE TABLE IF NOT EXISTS argos.ndm_hardware (
  device_id     UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  ent_index     BIGINT        NOT NULL CHECK (ent_index >= 0),
  class         SMALLINT,
  name          VARCHAR(255),
  descr         VARCHAR(255),
  model         VARCHAR(255),
  serial        VARCHAR(255),
  firmware      VARCHAR(255),
  software      VARCHAR(255),
  hardware_rev  VARCHAR(255),
  parent_index  BIGINT,
  fru           BOOLEAN,
  last_seen     TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (device_id, ent_index)
);

CREATE TABLE IF NOT EXISTS argos.ndm_neighbors (
  device_id         UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  protocol          VARCHAR(4)    NOT NULL CHECK (protocol IN ('lldp', 'cdp')),
  local_if_index    BIGINT        NOT NULL,
  remote_chassis_id VARCHAR(255)  NOT NULL,
  remote_port_id    VARCHAR(255)  NOT NULL,
  remote_sys_name   VARCHAR(255),
  remote_port_desc  VARCHAR(255),
  remote_mgmt_addr  INET,
  matched_device_id UUID          REFERENCES argos.ndm_devices(id) ON DELETE SET NULL,
  first_seen        TIMESTAMPTZ   NOT NULL DEFAULT now(),
  last_seen         TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (device_id, protocol, local_if_index, remote_chassis_id, remote_port_id)
);

CREATE TABLE IF NOT EXISTS argos.ndm_dependencies (
  child_device_id   UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  parent_device_id  UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  source            VARCHAR(16)   NOT NULL CHECK (source IN ('admin', 'lldp_suggested')),
  created_by        UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  created_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
  PRIMARY KEY (child_device_id, parent_device_id),
  CHECK (child_device_id <> parent_device_id)
);

CREATE INDEX IF NOT EXISTS ix_ndm_dependencies_parent ON argos.ndm_dependencies (parent_device_id);

-- Refuses a dependency that closes a cycle or makes an administrator chain deeper than 8 devices
-- (suggestions are not part of chains).
CREATE OR REPLACE FUNCTION argos.ndm_dependencies_check() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  up_depth   INT;
  down_depth INT;
BEGIN
  IF NEW.source <> 'admin' THEN
    RETURN NEW;
  END IF;
  IF EXISTS (
    WITH RECURSIVE up(id, depth) AS (
      SELECT NEW.parent_device_id, 0
      UNION
      SELECT d.parent_device_id, up.depth + 1 FROM argos.ndm_dependencies d
        JOIN up ON d.child_device_id = up.id
       WHERE d.source = 'admin' AND up.depth < 16)
    SELECT 1 FROM up WHERE id = NEW.child_device_id) THEN
    RAISE EXCEPTION 'ndm dependency cycle' USING ERRCODE = '23514';
  END IF;
  WITH RECURSIVE up(id, depth) AS (
    SELECT NEW.parent_device_id, 1
    UNION
    SELECT d.parent_device_id, up.depth + 1 FROM argos.ndm_dependencies d
      JOIN up ON d.child_device_id = up.id
     WHERE d.source = 'admin' AND up.depth < 16)
  SELECT max(depth) INTO up_depth FROM up;
  WITH RECURSIVE down(id, depth) AS (
    SELECT NEW.child_device_id, 1
    UNION
    SELECT d.child_device_id, down.depth + 1 FROM argos.ndm_dependencies d
      JOIN down ON d.parent_device_id = down.id
     WHERE d.source = 'admin' AND down.depth < 16)
  SELECT max(depth) INTO down_depth FROM down;
  IF up_depth + down_depth > 8 THEN
    RAISE EXCEPTION 'ndm dependency chain deeper than 8' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS ndm_dependencies_check ON argos.ndm_dependencies;
CREATE TRIGGER ndm_dependencies_check
  BEFORE INSERT OR UPDATE ON argos.ndm_dependencies
  FOR EACH ROW EXECUTE FUNCTION argos.ndm_dependencies_check();

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_interfaces TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_ip_addresses TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_hardware TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_neighbors TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.ndm_dependencies TO argos_app;
GRANT SELECT ON argos.ndm_interfaces TO argos_backup;
GRANT SELECT ON argos.ndm_ip_addresses TO argos_backup;
GRANT SELECT ON argos.ndm_hardware TO argos_backup;
GRANT SELECT ON argos.ndm_neighbors TO argos_backup;
GRANT SELECT ON argos.ndm_dependencies TO argos_backup;
