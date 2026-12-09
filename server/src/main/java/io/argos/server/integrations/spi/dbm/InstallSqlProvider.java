/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.Variant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The setup SQL of one engine (docs/21 section 5.1), a Spring bean per engine in {@code
 * io.argos.server.integrations..}; the install SQL endpoint finds them by vendor.
 */
public interface InstallSqlProvider {

  /** The engine. */
  DatabaseIdentity.Vendor vendor();

  /**
   * The setup script.
   *
   * @param variant where the database runs
   * @param serverVersion the server's major.minor version (the {@code version} fact of the {@code
   *     connection} item), or null when not known yet: then the newest supported version, with
   *     notes for older ones
   * @param username the monitoring account's name (validated by the caller as an identifier)
   * @param databases the databases to prepare (per-database objects), empty for the connection's
   */
  InstallScript script(
      Variant variant, @Nullable String serverVersion, String username, List<String> databases);
}
