-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V022: heap dumps (ADR-0010 C-282 (3), F-A39, SEC-94; 12 section 6.1,
-- 14 section 4.10, 16 section 5.1, 5.8). Rules of V001 apply: never edited once released, explicit
-- grants for every new table.
--
-- commands (V001, V011, V020):
--   type gains heap_dump (administrator, 30-minute cooldown per instance). Its command result is
--   only the agent's acknowledgement ({"state":"dumping", ...}); the dump itself travels over the
--   UploadArtifact RPC and is tracked in heap_dumps.
--   error_code gains 'disabled' (the agent's local diagnostics.heap-dump.enabled is false) and
--   'insufficient_space' (less usable disk than the used heap x 1.5 at the agent).
--
-- heap_dumps: one row per HEAP_DUMP command (the history of an instance).
--   command_id       the command (also the row id; no foreign key: commands are trimmed per
--                    instance independently, this row is the heap dump's own record)
--   app_id, instance_id  the target
--   requested_by     the administrator (users.id; no foreign key, a deleted user stays as an id)
--   status           requested (command queued or sent) | dumping (the agent acknowledged and is
--                    writing the dump) | uploading (UploadArtifact running) | available (stored,
--                    downloadable) | too_large (over the agent's diagnostics.heap-dump.max-bytes:
--                    not uploaded, agent_path names the file on the application server) | failed
--                    (error_code says why) | deleted (an administrator deleted it) | expired (the
--                    retention removed it)
--   error_code       of failed: the command's end (rejected, disabled, unsupported,
--                    insufficient_space, cooldown, agent_failed, agent_expired, ttl, timeout,
--                    session_ended, invalid_result) or the upload's (no_upload, dump_failed,
--                    upload_failed, upload_timeout, storage_full, too_large_for_server,
--                    invalid_upload, server_restarted)
--   source_bytes     the .hprof size before compression (header; progress denominator)
--   received_source_bytes  the source offset of the last data message (progress)
--   stored_bytes     bytes of the stored .hprof.gz (plaintext size, before encryption)
--   sha256           SHA-256 of the stored .hprof.gz, 64 hex characters (the agent's trailer,
--                    checked by the server)
--   key_enc          the artifact's random 256-bit data key, an envelope of the master key
--                    (16 section 8.3, AAD heap_dumps:key_enc:<command_id>): argos-admin secrets
--                    rekey re-encrypts it, secrets verify checks it; the file itself is never
--                    re-encrypted. Cleared when the file is deleted.
--   file_name        the encrypted file under argos.artifacts.dir (<command_id>.argos-artifact)
--   agent_path       the dump's path on the application server when the agent keeps it there
--                    (too_large, or diagnostics.heap-dump.keep-local). Not personal data; shown to
--                    administrators only.
--   requested_at, upload_started_at, completed_at, expires_at (completed_at +
--   argos.retention.heap-dumps-days, 7 days by default), deleted_at, deleted_by
--   Rows (without files) are kept as long as command results (argos.retention.command-results,
--   30 days after the request).
--
-- No personal data in the row; the encrypted file holds the whole heap (SEC-94: administrators
-- only, application scope, audited download).

SET search_path TO argos, public;

ALTER TABLE argos.commands DROP CONSTRAINT IF EXISTS ck_commands_type;
ALTER TABLE argos.commands ADD CONSTRAINT ck_commands_type
  CHECK (type IN ('thread_dump', 'thread_stack', 'self_diagnosis', 'reload_config', 'env_dump',
                  'heap_histogram', 'gc_run', 'loaded_classes', 'heap_dump'));

ALTER TABLE argos.commands DROP CONSTRAINT IF EXISTS ck_commands_error_code;
ALTER TABLE argos.commands ADD CONSTRAINT ck_commands_error_code
  CHECK (error_code IN ('rejected', 'cooldown', 'agent_failed', 'agent_expired', 'ttl', 'timeout',
                        'session_ended', 'invalid_result', 'unsupported', 'disabled',
                        'insufficient_space'));

CREATE TABLE IF NOT EXISTS argos.heap_dumps (
  command_id            UUID          PRIMARY KEY,
  app_id                INT           NOT NULL REFERENCES argos.apps(id) ON DELETE CASCADE,
  instance_id           INT           NOT NULL REFERENCES argos.instances(id) ON DELETE CASCADE,
  requested_by          UUID,
  status                VARCHAR(12)   NOT NULL
    CHECK (status IN ('requested', 'dumping', 'uploading', 'available', 'too_large', 'failed',
                      'deleted', 'expired')),
  error_code            VARCHAR(32),
  source_bytes          BIGINT        CHECK (source_bytes >= 0),
  received_source_bytes BIGINT        CHECK (received_source_bytes >= 0),
  stored_bytes          BIGINT        CHECK (stored_bytes >= 0),
  sha256                CHAR(64),
  key_enc               BYTEA,
  file_name             VARCHAR(255),
  agent_path            VARCHAR(4096),
  requested_at          TIMESTAMPTZ   NOT NULL,
  upload_started_at     TIMESTAMPTZ,
  completed_at          TIMESTAMPTZ,
  expires_at            TIMESTAMPTZ,
  deleted_at            TIMESTAMPTZ,
  deleted_by            UUID
);

-- The history of an instance, newest first.
CREATE INDEX IF NOT EXISTS ix_heap_dumps_instance
  ON argos.heap_dumps (instance_id, requested_at DESC);
-- The retention job and the stale-upload sweep (few rows).
CREATE INDEX IF NOT EXISTS ix_heap_dumps_open
  ON argos.heap_dumps (status) WHERE status IN ('requested', 'dumping', 'uploading', 'available');

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.heap_dumps TO argos_app;
GRANT SELECT ON argos.heap_dumps TO argos_backup;
