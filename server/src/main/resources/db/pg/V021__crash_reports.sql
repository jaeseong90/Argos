-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V021: JVM crash logs (ADR-0010 C-282 (2); 12 section 4.5, 13 section
-- 12.8, 14 section 4.10, 16 section 8.3). Rules of V001 apply: never edited once released,
-- explicit grants for every new table.
--
-- crash_reports: one row per hs_err_pid*.log file an agent reported (CrashReport, 11 section 4.2).
--   id               the report id (the API's crash id)
--   app_id, instance_id  the instance whose agent found the file (the crashed process ran there
--                    before the current one)
--   file_name        the file name only, no directory (<= 256 bytes)
--   file_size, file_mtime  size and last modification of the original file: with instance_id and
--                    file_name the deduplication key (a file reported again by the next agent
--                    start is the same row)
--   crash_ts         the crash time read from the file (its Time: line), else the file's mtime
--   pid              the crashed process's pid (from the file name; 0 when unknown)
--   summary          the first error line of the header, masked by the agent (<= 1 KiB): the
--                    error kind and signal (SIGSEGV ... at pc=..., pid=..., tid=...). Shown to
--                    viewers in the list
--   body_enc         the allowed sections (masked by the agent, SEC-20 rules), gzip-compressed and
--                    encrypted with the 16 section 8.3 envelope like command results (associated
--                    data crash_reports:body_enc:<id>); read by operators only
--   body_size        the plain body bytes; truncated: the agent cut the file or the body at 256 KiB
--   received_at      when the server stored it
--   Rows are deleted 90 days after received_at (the crash report retention job, once a day). Deleting an
--   application or an instance deletes its reports.
--
-- Personal data: the body may hold host names, paths and thread names; secrets are masked by the
-- agent before sending and the body is encrypted at rest (02 data classification).

SET search_path TO argos, public;

CREATE TABLE IF NOT EXISTS argos.crash_reports (
  id           BIGSERIAL     PRIMARY KEY,
  app_id       INT           NOT NULL REFERENCES argos.apps(id) ON DELETE CASCADE,
  instance_id  INT           NOT NULL REFERENCES argos.instances(id) ON DELETE CASCADE,
  file_name    VARCHAR(256)  NOT NULL,
  file_size    BIGINT        NOT NULL CHECK (file_size >= 0),
  file_mtime   TIMESTAMPTZ   NOT NULL,
  crash_ts     TIMESTAMPTZ   NOT NULL,
  pid          BIGINT        NOT NULL DEFAULT 0 CHECK (pid >= 0),
  summary      VARCHAR(1024) NOT NULL DEFAULT '',
  body_enc     BYTEA         NOT NULL,
  body_size    INT           NOT NULL CHECK (body_size >= 0),
  truncated    BOOLEAN       NOT NULL DEFAULT FALSE,
  received_at  TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- The deduplication key of C-282 (2): (instance, file name, size, modification time).
CREATE UNIQUE INDEX IF NOT EXISTS ux_crash_reports_file
  ON argos.crash_reports (instance_id, file_name, file_size, file_mtime);
-- The list of an instance, newest crash first.
CREATE INDEX IF NOT EXISTS ix_crash_reports_instance
  ON argos.crash_reports (instance_id, crash_ts DESC);
-- The alert metric jvm_crashes (an application's reports in a window).
CREATE INDEX IF NOT EXISTS ix_crash_reports_app
  ON argos.crash_reports (app_id, crash_ts DESC);

-- UPDATE: argos-admin secrets rekey re-encrypts body_enc (16 section 8.3).
GRANT SELECT, INSERT, UPDATE, DELETE ON argos.crash_reports TO argos_app;
GRANT USAGE ON SEQUENCE argos.crash_reports_id_seq TO argos_app;
GRANT SELECT ON argos.crash_reports TO argos_backup;
GRANT SELECT ON SEQUENCE argos.crash_reports_id_seq TO argos_backup;
