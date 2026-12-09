-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V038: the liveness cause of an instance state (JENNIFER P0 (1), ADR-0011
-- C-320, C-321, 12 §4.2) and the command type 'active_profile' (C-319, at the end). Rules of V001
-- apply: never edited once released, explicit grants for every new table (none here: one column on
-- instances, which argos_app already reads and writes, and two redefined CHECK constraints).
--
-- instances.status takes a fifth value, 'BUSY' (heartbeats stopped while recent GC or stall
-- evidence says the JVM is alive and paused; UI 'Busy'). The column is VARCHAR(8) without a CHECK
-- constraint (V001), so the value needs no schema change; the column comment below documents it.
-- 'STALE' keeps its name and now means "connection lost, suspected down" (UI 'Suspected down').
--
-- instances.status_cause: why the instance is STALE, BUSY or DOWN, NULL while UP or WARN (and for
-- rows written before this version):
--   stream_closed              the session stream ended without AgentBye
--   heartbeat_missed           no heartbeat for argos.collector.suspect-after, no busy evidence
--   gc_pressure                no heartbeat, recent GC evidence (long pause, full heap, GC ratio)
--   stall                      no heartbeat, recent stall of the agent's watch tick
--   command                    no heartbeat while a heap dump or GC command is in flight
--   busy_timeout               BUSY for argos.collector.busy-max
--   no_reconnect_after_restart no reconnect within argos.collector.startup-grace of a server start
--   agent_bye                  the AgentBye grace (5 minutes) ended without a reconnect
-- An operational value of the server (no collected data, no personal data; 02 data classification).

SET search_path TO argos, public;

ALTER TABLE argos.instances ADD COLUMN IF NOT EXISTS status_cause VARCHAR(32);

COMMENT ON COLUMN argos.instances.status IS
  'UP|WARN|BUSY|STALE|DOWN (F-S28, 12 §4.2). STALE = connection lost, suspected down (C-320);'
  ' BUSY = heartbeats stopped with recent GC or stall evidence (C-320)';
COMMENT ON COLUMN argos.instances.status_cause IS
  'Liveness cause of STALE, BUSY or DOWN (C-320): stream_closed|heartbeat_missed|gc_pressure|stall'
  '|command|busy_timeout|no_reconnect_after_restart|agent_bye; NULL while UP or WARN';

-- The command 'active_profile' (ADR-0011 C-319, the partial profile of one running transaction,
-- JENNIFER P0 (3)) and its two failure codes: 'not_active' (the transaction already ended, the
-- screen offers its detail) and 'not_found' (no such transaction on that instance) (11 §8.2,
-- T-SV-377d). Same shape as V022, which wrote the last definitions; JP0 has no other PG number for
-- them (V038 and V039 only).
ALTER TABLE argos.commands DROP CONSTRAINT IF EXISTS ck_commands_type;
ALTER TABLE argos.commands ADD CONSTRAINT ck_commands_type
  CHECK (type IN ('thread_dump', 'thread_stack', 'self_diagnosis', 'reload_config', 'env_dump',
                  'heap_histogram', 'gc_run', 'loaded_classes', 'heap_dump', 'active_profile'));

ALTER TABLE argos.commands DROP CONSTRAINT IF EXISTS ck_commands_error_code;
ALTER TABLE argos.commands ADD CONSTRAINT ck_commands_error_code
  CHECK (error_code IN ('rejected', 'cooldown', 'agent_failed', 'agent_expired', 'ttl', 'timeout',
                        'session_ended', 'invalid_result', 'unsupported', 'disabled',
                        'insufficient_space', 'not_active', 'not_found'));
