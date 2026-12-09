/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded;

import io.argos.server.integrations.collectors.mysql.MysqlInstallSql;
import io.argos.server.integrations.collectors.oracle.OracleInstallSql;
import io.argos.server.integrations.collectors.postgres.PostgresInstallSql;
import io.argos.server.integrations.collectors.sqlserver.SqlServerInstallSql;
import io.argos.server.integrations.spi.dbm.InstallSqlProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The setup SQL of each engine (docs/21 section 5.1) as {@link InstallSqlProvider} beans: the
 * install SQL endpoint finds them by vendor. The providers live in the portable core (no Spring),
 * so their beans are declared here, one method per engine.
 */
@Configuration(proxyBeanMethods = false)
public class DbmInstallSqlConfiguration {

  /** MySQL (DBM-MYSQL lane). */
  @Bean
  InstallSqlProvider mysqlInstallSql() {
    return new MysqlInstallSql();
  }

  /** PostgreSQL (DBM-PG lane). */
  @Bean
  InstallSqlProvider postgresInstallSql() {
    return new PostgresInstallSql();
  }

  /** SQL Server (DBM-MSSQL-ORACLE lane). */
  @Bean
  InstallSqlProvider sqlServerInstallSql() {
    return new SqlServerInstallSql();
  }

  /** Oracle (DBM-MSSQL-ORACLE lane). */
  @Bean
  InstallSqlProvider oracleInstallSql() {
    return new OracleInstallSql();
  }
}
