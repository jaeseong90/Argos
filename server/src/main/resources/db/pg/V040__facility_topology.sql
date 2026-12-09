-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V040: saved topology maps and the facility views (sites, rooms, racks,
-- structures and rack items) of docs/25 section 1 (ADR-0011 C-322; 02 data classification). Rules
-- of V001 apply: never edited once released, explicit grants for every new table.
--
-- Placement data the operators type, not collected data. Every row has version (optimistic
-- locking: a write names the version it read, 409 version_conflict otherwise), created_at,
-- updated_at and updated_by (the user of the last write; NULL once that user is deleted). Names
-- are unique ignoring case within their parent. The server enforces the limits (sites 50, rooms
-- 200, racks 2,000, structures 2,000, rack items 20,000 and 120 per rack, maps 100), the grid and
-- U overlaps and the sizes inside the room or rack; the checks here are the hard bounds.
--
-- facility_sites: a building or data centre. name 1 to 64, description at most 256.
-- facility_rooms: a computer room of a site (deleted with the site). grid_cols 4 to 60, grid_rows
--   4 to 40: one cell holds one rack. notes at most 256.
-- facility_racks: a rack of a room (deleted with the room). name 1 to 32, u_height 1 to 60
--   (default 42), numbering bottom_up (U1 at the bottom, default) or top_down, x and y the cell
--   (0-based), w and h 1 or 2 cells, facing the direction the front faces (N, E, S, W).
-- facility_structures: what else is drawn on the floor plan (aisle, door, ups, cooling, pillar,
--   pdu, other), with a label of at most 32 characters; no status.
-- facility_rack_items: what is mounted in a rack (deleted with the rack): u_start (from 1),
--   u_size 1 to 20, face front, rear or full (both faces), kind device, patch_panel, blank, pdu or
--   other, entity_id a network_device, host or database entity (no foreign key: entities are
--   written by the catalog in the background) or NULL, label at most 64 (required without an
--   entity), notes at most 256. When an entity is deleted (catalog clean-up, merge, device
--   deletion) the trigger below keeps the item, moves entity_id to deleted_entity_id and keeps the
--   entity's last name in label (when the item had no label of its own), so the rack shows a
--   deleted target; setting an entity again clears deleted_entity_id.
-- topology_maps: a saved topology map: name 1 to 64, description at most 256, scope (JSON object:
--   teams[], namespaces[], device_types[], tags[], devices[] (entity ids as strings, at most 500),
--   include_unmanaged, include_dependencies, util_threshold 50 to 99), layout (JSON object: node id
--   to [x, y], at most 600 positions), layout_mode auto or manual. The "all devices" map is not
--   stored. Both JSON documents are at most 64 KiB.
--
-- No personal data and no secret: operator-typed names, labels, descriptions and notes (rendered
-- as text only, SEC-131; the diagnostic bundle carries counts only), cell and U positions, entity
-- ids.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.facility_sites (
  id           UUID          PRIMARY KEY,
  name         VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  description  VARCHAR(256),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_facility_sites_name ON argos.facility_sites (lower(name));

CREATE TABLE IF NOT EXISTS argos.facility_rooms (
  id           UUID          PRIMARY KEY,
  site_id      UUID          NOT NULL REFERENCES argos.facility_sites(id) ON DELETE CASCADE,
  name         VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  grid_cols    SMALLINT      NOT NULL CHECK (grid_cols BETWEEN 4 AND 60),
  grid_rows    SMALLINT      NOT NULL CHECK (grid_rows BETWEEN 4 AND 40),
  notes        VARCHAR(256),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_facility_rooms_name
  ON argos.facility_rooms (site_id, lower(name));

CREATE TABLE IF NOT EXISTS argos.facility_racks (
  id           UUID          PRIMARY KEY,
  room_id      UUID          NOT NULL REFERENCES argos.facility_rooms(id) ON DELETE CASCADE,
  name         VARCHAR(32)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 32),
  u_height     SMALLINT      NOT NULL DEFAULT 42 CHECK (u_height BETWEEN 1 AND 60),
  numbering    VARCHAR(9)    NOT NULL DEFAULT 'bottom_up'
                 CHECK (numbering IN ('bottom_up', 'top_down')),
  x            SMALLINT      NOT NULL CHECK (x BETWEEN 0 AND 59),
  y            SMALLINT      NOT NULL CHECK (y BETWEEN 0 AND 39),
  w            SMALLINT      NOT NULL DEFAULT 1 CHECK (w BETWEEN 1 AND 2),
  h            SMALLINT      NOT NULL DEFAULT 1 CHECK (h BETWEEN 1 AND 2),
  facing       CHAR(1)       NOT NULL DEFAULT 'S' CHECK (facing IN ('N', 'E', 'S', 'W')),
  notes        VARCHAR(256),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_facility_racks_name
  ON argos.facility_racks (room_id, lower(name));

CREATE TABLE IF NOT EXISTS argos.facility_structures (
  id           UUID          PRIMARY KEY,
  room_id      UUID          NOT NULL REFERENCES argos.facility_rooms(id) ON DELETE CASCADE,
  kind         VARCHAR(8)    NOT NULL
                 CHECK (kind IN ('aisle', 'door', 'ups', 'cooling', 'pillar', 'pdu', 'other')),
  label        VARCHAR(32),
  x            SMALLINT      NOT NULL CHECK (x BETWEEN 0 AND 59),
  y            SMALLINT      NOT NULL CHECK (y BETWEEN 0 AND 39),
  w            SMALLINT      NOT NULL CHECK (w BETWEEN 1 AND 60),
  h            SMALLINT      NOT NULL CHECK (h BETWEEN 1 AND 40),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS ix_facility_structures_room ON argos.facility_structures (room_id);

CREATE TABLE IF NOT EXISTS argos.facility_rack_items (
  id           UUID          PRIMARY KEY,
  rack_id      UUID          NOT NULL REFERENCES argos.facility_racks(id) ON DELETE CASCADE,
  u_start      SMALLINT      NOT NULL CHECK (u_start BETWEEN 1 AND 60),
  u_size       SMALLINT      NOT NULL CHECK (u_size BETWEEN 1 AND 20),
  face         VARCHAR(5)    NOT NULL CHECK (face IN ('front', 'rear', 'full')),
  kind         VARCHAR(11)   NOT NULL
                 CHECK (kind IN ('device', 'patch_panel', 'blank', 'pdu', 'other')),
  entity_id    BIGINT,
  deleted_entity_id BIGINT,
  label        VARCHAR(64),
  notes        VARCHAR(256),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL,
  CONSTRAINT ck_facility_rack_items_target CHECK (entity_id IS NOT NULL OR label IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS ix_facility_rack_items_rack ON argos.facility_rack_items (rack_id);
CREATE INDEX IF NOT EXISTS ix_facility_rack_items_entity ON argos.facility_rack_items (entity_id)
  WHERE entity_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS argos.topology_maps (
  id           UUID          PRIMARY KEY,
  name         VARCHAR(64)   NOT NULL CHECK (char_length(name) BETWEEN 1 AND 64),
  description  VARCHAR(256),
  scope        JSONB         NOT NULL DEFAULT '{}'::jsonb,
  layout       JSONB         NOT NULL DEFAULT '{}'::jsonb,
  layout_mode  VARCHAR(6)    NOT NULL DEFAULT 'auto' CHECK (layout_mode IN ('auto', 'manual')),
  version      INT           NOT NULL DEFAULT 1 CHECK (version >= 1),
  created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
  updated_by   UUID          REFERENCES argos.users(id) ON DELETE SET NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_topology_maps_name ON argos.topology_maps (lower(name));

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_topology_maps_json') THEN
    ALTER TABLE argos.topology_maps
      ADD CONSTRAINT ck_topology_maps_json
      CHECK (jsonb_typeof(scope) = 'object' AND jsonb_typeof(layout) = 'object'
             AND octet_length(scope::text) <= 65536 AND octet_length(layout::text) <= 65536);
  END IF;
END
$$;

-- An entity row that goes keeps its rack items: entity_id cleared, the last name kept as label.
CREATE OR REPLACE FUNCTION argos.facility_entity_deleted() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  UPDATE argos.facility_rack_items
     SET label = COALESCE(label, left(OLD.name, 64)),
         deleted_entity_id = OLD.entity_id,
         entity_id = NULL
   WHERE entity_id = OLD.entity_id;
  RETURN OLD;
END
$$;

DROP TRIGGER IF EXISTS tr_facility_entity_deleted ON argos.entities;
CREATE TRIGGER tr_facility_entity_deleted
  AFTER DELETE ON argos.entities
  FOR EACH ROW EXECUTE FUNCTION argos.facility_entity_deleted();

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.facility_sites TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.facility_rooms TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.facility_racks TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.facility_structures TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.facility_rack_items TO argos_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.topology_maps TO argos_app;
GRANT SELECT ON argos.facility_sites TO argos_backup;
GRANT SELECT ON argos.facility_rooms TO argos_backup;
GRANT SELECT ON argos.facility_racks TO argos_backup;
GRANT SELECT ON argos.facility_structures TO argos_backup;
GRANT SELECT ON argos.facility_rack_items TO argos_backup;
GRANT SELECT ON argos.topology_maps TO argos_backup;
