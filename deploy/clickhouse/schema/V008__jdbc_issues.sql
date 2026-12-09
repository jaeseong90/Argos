-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V008: JDBC resource issues (JENNIFER P0, ADR-0011 C-310, 12 section
-- 5.14.1, 13 section 3.9). Rendered and checked like V001 (13 section 13.2, ADR-0007 C-56):
-- placeholders {db} and {p} only, every statement idempotent, metadata-only ALTERs.
--
--   xlog.jdbc_issues      TransactionRecord.jdbc_issue_flags: the JdbcIssueKind bits judged in
--                         the transaction (bit 1 << (kind - 1); 1 connection_not_closed,
--                         2 statement_not_closed, 3 resultset_not_closed, 4 commit_missing,
--                         5 fetch_excess, 6 connection_held_long). Default 0 (none, also every
--                         row written before V008 and by an older agent).
--   profile_step.type     the step type Enum8 gains 'JDBC_ISSUE' = 12 (11 StepType.JDBC_ISSUE;
--                         field reuse in proto/README.md "profile_step"). Adding an enum value
--                         changes metadata only; the existing values keep their numbers.
--
-- The batch writer names its columns explicitly (13 section 7.4), so a writer that does not know
-- jdbc_issues keeps working and its rows read 0. The server announces "jdbc_issue_step" in
-- ServerHello.features only with this schema in place (C-310).

ALTER TABLE {db}.{p}xlog ADD COLUMN IF NOT EXISTS jdbc_issues UInt8 DEFAULT 0;

ALTER TABLE {db}.{p}profile_step MODIFY COLUMN type
    Enum8('SQL' = 1, 'DBC' = 2, 'COMMIT' = 3, 'ROLLBACK' = 4, 'HTTP' = 5,
          'METHOD' = 6, 'ASYNC' = 7, 'ERROR' = 8, 'STACK' = 9, 'MESSAGE' = 10,
          'SUMMARY' = 11, 'JDBC_ISSUE' = 12);
