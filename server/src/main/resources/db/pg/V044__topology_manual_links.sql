-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V044: manual topology links and saved map annotations of docs/26
-- sections 3.3 and 3.4 (ADR-0011 C-327; 02 data classification, 06 SEC-136). Rules of V001 apply:
-- never edited once released, explicit grants for every new table.
--
-- topology_manual_links: a connection the operators draw between two network devices that LLDP
--   and CDP do not report (a firewall, a load balancer, a carrier line). A global fact, not a map's:
--   every map holding both devices shows it. a_device_id and b_device_id are two different NDM
--   devices (the link goes with either device). a_if_basis and b_if_basis are the identity basis
--   of the chosen interface (docs/24 section 5.6: name:..., descr:... or idx:...; NULL without an
--   interface) and a_if_name and b_if_name its display name when chosen (shown while the
--   interface is gone from the inventory). description at most 128 characters. created_by and
--   updated_by are the users of the first and last write (NULL once that user is deleted). The
--   server enforces at most 5,000 links, one link per pair of devices and interfaces, and the
--   version (optimistic locking: 409 version_conflict); an LLDP or CDP observation of the same
--   connection wins on the map (the link is then marked observed).
-- topology_maps.annotations: the annotations of a saved map (JSON object): areas[] (id, x, y, w,
--   h, name at most 64, color one of six), notes[] (id, x, y, text at most 256) and submaps[] (id,
--   x, y, map_id of another saved map), at most 50 of each, and utilization_labels (boolean). At
--   most 64 KiB like the other JSON columns of the map.
-- facility_structures.kind: adds wall (the drawing tools of docs/26 section 4.3 draw walls); the
--   inline check of V040 is replaced by ck_facility_structures_kind.
--
-- No personal data and no secret: operator-typed descriptions, names and note texts (rendered as
-- text only, SEC-131; the diagnostic bundle carries counts only), device ids and interface names.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.topology_manual_links (
  id           UUID          PRIMARY KEY,
  a_device_id  UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  a_if_basis   VARCHAR(300)  CHECK (a_if_basis IS NULL OR char_length(a_if_basis) BETWEEN 1 AND 300),
  a_if_name    VARCHAR(255),
  b_device_id  UUID          NOT NULL REFERENCES argos.ndm_devices(id) ON DELETE CASCADE,
  b_if_basis   VARCHAR(300)  CHECK (b_if_basis IS NULL OR char_length(b_if_basis) BETWEEN 1 AND 300),
  b_if_name    VARCHAR(255),
  description  VARCHAR(128),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  created_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  CONSTRAINT ck_topology_manual_links_ends CHECK (a_device_id <> b_device_id)
);

CREATE INDEX IF NOT EXISTS ix_topology_manual_links_a ON argos.topology_manual_links (a_device_id);
CREATE INDEX IF NOT EXISTS ix_topology_manual_links_b ON argos.topology_manual_links (b_device_id);

ALTER TABLE argos.topology_maps
  ADD COLUMN IF NOT EXISTS annotations JSONB NOT NULL DEFAULT '{}'::jsonb;

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_topology_maps_annotations') THEN
    ALTER TABLE argos.topology_maps
      ADD CONSTRAINT ck_topology_maps_annotations
      CHECK (jsonb_typeof(annotations) = 'object' AND octet_length(annotations::text) <= 65536);
  END IF;
END
$$;

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.topology_manual_links TO argos_app;
GRANT SELECT ON argos.topology_manual_links TO argos_backup;

DO $$
DECLARE
  c RECORD;
BEGIN
  FOR c IN
    SELECT conname FROM pg_constraint
     WHERE conrelid = 'argos.facility_structures'::regclass AND contype = 'c'
       AND conname <> 'ck_facility_structures_kind'
       AND pg_get_constraintdef(oid) LIKE '%kind%pillar%'
  LOOP
    EXECUTE format('ALTER TABLE argos.facility_structures DROP CONSTRAINT %I', c.conname);
  END LOOP;
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_facility_structures_kind') THEN
    ALTER TABLE argos.facility_structures
      ADD CONSTRAINT ck_facility_structures_kind
      CHECK (kind IN ('aisle', 'wall', 'door', 'ups', 'cooling', 'pillar', 'pdu', 'other'));
  END IF;
END
$$;
