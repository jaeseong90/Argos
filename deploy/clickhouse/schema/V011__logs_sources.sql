-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V011: log lines of the host agent in logs (ADR-0011 C-340, docs/23
-- sections 2.2 to 4). Rendered and checked like V001 (13 section 13.2, ADR-0007 C-56):
-- placeholders {db} and {p} only, every statement idempotent, metadata-only ALTERs (existing parts
-- read the defaults, so every row written before V011 stays a valid Java agent line).
--
--   logs.entity_id   the host entity (ADR-0011 C-288) of a host agent line (file, nginx,
--                    journal); 0 for a Java agent line, whose app_id and instance_id say where it
--                    comes from. A host line has app_id 0 and instance_id 0, so the sort key
--                    (app_id, ts) keeps host lines together; idx_entity finds one host's lines.
--   logs.source      java (the Java agent, also every row before V011), file (a --log file
--                    without a name) or the operator's name for it, nginx, nginx_error, journald.
--   logs.file        the path of the file a line was read from ('' for Java agent and journal
--                    lines), at most 255 characters.
--   logs.attributes  what the server parsed from the line (docs/23 section 4: nginx request,
--                    status, request_time, upstream fields, X-Forwarded-For; the nginx error
--                    severity and upstream failure cause; the journal unit and priority), masked
--                    like the message (ADR-0010 C-280 rules), at most 32 keys.
--
-- The log writer names its columns (RowBinaryWithNamesAndTypes), so a writer that does not know
-- these columns keeps working and its rows read the defaults.

ALTER TABLE {db}.{p}logs
    ADD COLUMN IF NOT EXISTS entity_id UInt64 DEFAULT 0,
    ADD COLUMN IF NOT EXISTS source LowCardinality(String) DEFAULT 'java',
    ADD COLUMN IF NOT EXISTS file LowCardinality(String) DEFAULT '',
    ADD COLUMN IF NOT EXISTS attributes Map(LowCardinality(String), String),
    ADD INDEX IF NOT EXISTS idx_entity entity_id TYPE bloom_filter(0.01) GRANULARITY 4;
