-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V039: a user's alert sound and desktop notification settings (JENNIFER
-- P0 (3), ADR-0011 C-313, C-314; 12 §5.14.3, 13 §3.9, 14 §4.1, 16 §8.9, 02 data classification).
-- Rules of V001 apply: never edited once released, explicit grants for every new table.
--
-- user_preferences: one row per user that saved its settings (a user without a row has the
--   defaults: sound off, desktop notifications off, lowest severity critical, repeat 60 s, volume
--   70, resolved chime off, every visible application). Written by PUT /auth/me/preferences only,
--   for the caller itself.
--   prefs       the stored settings as a JSON object of the known keys (the server checks the key
--               allow list and every value range before it writes; at most 4 KiB):
--                 {"alert_sound": {"enabled": bool, "min_severity": "warn"|"critical",
--                                  "repeat_s": 0|30|60|300, "volume": 0..100,
--                                  "resolved_chime": bool},
--                  "desktop_notify": {"enabled": bool, "min_severity": "warn"|"critical"},
--                  "alert_scope": "all_visible"|"my_teams"}
--   updated_at  the last change
--   Deleting a user (an anonymisation: users rows stay) deletes its row in the server; a hard
--   delete cascades.
--
-- No secret and no personal data: switches, a severity, numbers and a scope name. The server never
-- decides a sound or a notification from it; the browser does, from the WebSocket alert push.

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.user_preferences (
  user_id     UUID         PRIMARY KEY REFERENCES argos.users(id) ON DELETE CASCADE,
  prefs       JSONB        NOT NULL DEFAULT '{}'::jsonb,
  updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_user_preferences_prefs') THEN
    ALTER TABLE argos.user_preferences
      ADD CONSTRAINT ck_user_preferences_prefs
      CHECK (jsonb_typeof(prefs) = 'object' AND octet_length(prefs::text) <= 4096);
  END IF;
END
$$;

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.user_preferences TO argos_app;
GRANT SELECT ON argos.user_preferences TO argos_backup;
