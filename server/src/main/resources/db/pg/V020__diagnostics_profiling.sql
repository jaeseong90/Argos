-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V020: diagnostic commands and dynamic method profiling (ADR-0010 C-279
-- (5), (6); 12 section 6.1, 6.3, 14 section 4.10, 16 section 5.1). Rules of V001 apply: never
-- edited once released, explicit grants for every new table.
--
-- commands (V001, V011):
--   type gains the diagnostic commands of F-A17: heap_histogram (administrator, 10-minute cooldown;
--   the JVM runs a full GC first), gc_run (administrator, 10-minute cooldown) and loaded_classes
--   (operator; args.prefix, a package prefix). Results are stored like every command result
--   (command_results.body_enc, the 16 section 8.3 envelope, 30-day retention).
--   error_code gains 'unsupported': the agent refused the command because its JVM cannot run it
--   (no HotSpot DiagnosticCommand, explicit GC disabled, no instrumentation).
--
-- profiling_sessions: the dynamic method profiling sessions of F-A18 (one row per session, the
--   history of an instance). A session is temporary custom method rules pushed to one instance
--   with a TTL; the agent reverts them by itself when the TTL ends, even without the server.
--   id               the session id, also the change_id of the ConfigPush that starts it
--   app_id, instance_id  the target (one instance)
--   methods          the rules: <class glob>#<method glob>, 1 to 50 (code identifiers, no
--                    collected data); forbidden prefixes are refused before anything is stored
--   ttl_s            60 to 1800 (1 to 30 minutes)
--   status           starting (pushed, waiting for the agent's ConfigApplyResult) | active (the
--                    agent applied it) | stopping (an early stop was pushed) | stopped (stopped
--                    early) | expired (the TTL ended) | failed (the agent refused it, or no answer)
--   requested_by, requested_at  who started it and when
--   started_at, ends_at  when the agent applied it and when its TTL ends (started_at + ttl_s)
--   ended_at, end_reason  when and why it ended: ttl | stopped | rejected | no_result
--   stopped_by, stop_change_id  the administrator of an early stop and the change id of its push
--   agent_reverted_at  when the agent reported the revert (AgentEvent PROFILING_ENDED); null when
--                    the end was recorded by the server's own clock only
--   retransformed_classes  classes the agent retransformed at the start
--   reject_code      the agent's RejectCode of a refused start (not_allowed, unknown_key,
--                    invalid_value, forbidden_pattern, limit_exceeded) or the server's
--                    no_result / instance_offline
--   At most one session per instance is not final (the partial unique index). Rows are kept as
--   long as command results (argos.retention.command-results, 30 days after their end).
--
-- No personal data: user ids, instance ids and method patterns.

SET search_path TO argos, public;

ALTER TABLE argos.commands DROP CONSTRAINT IF EXISTS ck_commands_type;
ALTER TABLE argos.commands ADD CONSTRAINT ck_commands_type
  CHECK (type IN ('thread_dump', 'thread_stack', 'self_diagnosis', 'reload_config', 'env_dump',
                  'heap_histogram', 'gc_run', 'loaded_classes'));

ALTER TABLE argos.commands DROP CONSTRAINT IF EXISTS ck_commands_error_code;
ALTER TABLE argos.commands ADD CONSTRAINT ck_commands_error_code
  CHECK (error_code IN ('rejected', 'cooldown', 'agent_failed', 'agent_expired', 'ttl', 'timeout',
                        'session_ended', 'invalid_result', 'unsupported'));

CREATE TABLE IF NOT EXISTS argos.profiling_sessions (
  id                    UUID          PRIMARY KEY,
  app_id                INT           NOT NULL REFERENCES argos.apps(id) ON DELETE CASCADE,
  instance_id           INT           NOT NULL REFERENCES argos.instances(id) ON DELETE CASCADE,
  methods               TEXT[]        NOT NULL
    CHECK (cardinality(methods) BETWEEN 1 AND 50),
  ttl_s                 INT           NOT NULL CHECK (ttl_s BETWEEN 60 AND 1800),
  status                VARCHAR(10)   NOT NULL
    CHECK (status IN ('starting', 'active', 'stopping', 'stopped', 'expired', 'failed')),
  requested_by          UUID,
  requested_at          TIMESTAMPTZ   NOT NULL,
  started_at            TIMESTAMPTZ,
  ends_at               TIMESTAMPTZ,
  ended_at              TIMESTAMPTZ,
  end_reason            VARCHAR(16)
    CHECK (end_reason IN ('ttl', 'stopped', 'rejected', 'no_result')),
  stopped_by            UUID,
  stop_change_id        UUID,
  agent_reverted_at     TIMESTAMPTZ,
  retransformed_classes INT,
  reject_code           VARCHAR(24)
);

-- The history of an instance, newest first.
CREATE INDEX IF NOT EXISTS ix_profiling_sessions_instance
  ON argos.profiling_sessions (instance_id, requested_at DESC);
-- One live session per instance.
CREATE UNIQUE INDEX IF NOT EXISTS ux_profiling_sessions_live
  ON argos.profiling_sessions (instance_id) WHERE status IN ('starting', 'active', 'stopping');
-- The periodic check of live sessions (few rows).
CREATE INDEX IF NOT EXISTS ix_profiling_sessions_status
  ON argos.profiling_sessions (status) WHERE status IN ('starting', 'active', 'stopping');

GRANT SELECT, INSERT, UPDATE, DELETE ON argos.profiling_sessions TO argos_app;
GRANT SELECT ON argos.profiling_sessions TO argos_backup;
