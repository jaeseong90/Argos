/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.Reasons;
import java.util.List;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * The fix hints of the MySQL capabilities (docs/21 section 5.2: the reason and the statement that
 * fixes it), written for the monitoring account the probe saw ({@code CURRENT_USER()}).
 */
final class MysqlHints {
  private MysqlHints() {}

  /** The account as a MySQL account name ({@code 'argos'@'%'}). */
  static String account(MysqlProbe probe) {
    return account(probe.account());
  }

  /** {@code user@host} as {@code 'user'@'host'}, or a placeholder. */
  static String account(@Nullable String currentUser) {
    if (currentUser == null || currentUser.isBlank()) {
      return "<monitoring account>";
    }
    int at = currentUser.lastIndexOf('@');
    String user = at < 0 ? currentUser : currentUser.substring(0, at);
    String host = at < 0 ? "%" : currentUser.substring(at + 1);
    return MysqlInstallSql.literal(user) + "@" + MysqlInstallSql.literal(host);
  }

  static String performanceSchemaOff(MysqlProbe probe) {
    return probe.aws()
        ? "The Performance Schema is off. Set performance_schema = 1 in the DB parameter group and"
            + " reboot the instance (setup guide)."
        : Reasons.hint(Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF);
  }

  static String performanceSchemaGrant(MysqlProbe probe) {
    return "The monitoring account may not read performance_schema. Run: GRANT SELECT ON"
        + " performance_schema.* TO "
        + account(probe)
        + ";";
  }

  static String process(MysqlProbe probe) {
    return "The monitoring account lacks PROCESS: other sessions' transactions, lock waits and"
        + " InnoDB metrics are hidden without an error. Run: GRANT PROCESS ON *.* TO "
        + account(probe)
        + ";";
  }

  static String replication(MysqlProbe probe) {
    return "The monitoring account may not read the replica status. Run: "
        + (probe.version().mariadb() && probe.version().atLeast(10, 5, 2)
            ? "GRANT BINLOG MONITOR, REPLICA MONITOR ON *.* TO "
            : "GRANT REPLICATION CLIENT ON *.* TO ")
        + account(probe)
        + ";";
  }

  static String consumers(MysqlProbe probe, List<String> names) {
    String in = names.stream().map(n -> "'" + n + "'").collect(Collectors.joining(", "));
    String keep =
        probe.aws()
            ? " It is lost when the instance restarts: run it again after each reboot or keep it"
                + " on with the optional event of the setup guide."
            : " It is lost at restart: also add "
                + names.stream()
                    .map(n -> "performance-schema-consumer-" + n.replace('_', '-') + " = ON")
                    .collect(Collectors.joining(", "))
                + " to the [mysqld] section of my.cnf.";
    return "Performance Schema consumers are disabled ("
        + String.join(", ", names)
        + "). As an administrator run: UPDATE performance_schema.setup_consumers SET ENABLED ="
        + " 'YES' WHERE NAME IN ("
        + in
        + ");"
        + keep;
  }

  static String explainMissing(MysqlProbe probe) {
    return "No EXPLAIN procedure the account may run"
        + (probe.explainRouter() ? " in the statement's schema" : " (argos.explain_statement)")
        + ", so no plans are collected. Run the setup steps for plans with the schemas to"
        + " explain.";
  }

  static String textLengthShort(MysqlProbe probe) {
    return "performance_schema_max_sql_text_length is "
        + probe.maxSqlTextLength()
        + " bytes: longer statements are cut and get no plan. Set it, max_digest_length and"
        + " performance_schema_max_digest_length to 4096 "
        + (probe.aws() ? "in the DB parameter group and reboot." : "in my.cnf and restart.");
  }

  static String metadataHidden(MysqlProbe probe) {
    return "The monitoring account sees no index definitions of the application schemas. For each"
        + " schema run: GRANT REFERENCES ON `<schema>`.* TO "
        + account(probe)
        + "; (definitions only, no access to the data).";
  }

  static String digestTableFull(MysqlProbe probe) {
    return "The statement digest table is full ("
        + (probe.digestsSize() > 0 ? probe.digestsSize() + " rows" : "autosized")
        + "): new statements are missing from the top queries. Raise"
        + " performance_schema_digests_size "
        + (probe.aws() ? "in the DB parameter group (reboot)" : "in my.cnf (restart)")
        + ", or TRUNCATE performance_schema.events_statements_summary_by_digest to start over.";
  }
}
