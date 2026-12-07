/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.fixture;

import io.argos.server.config.ArgosProperties;

/** Negative fixture of the portability rule: a server package in the portable core. */
public final class ServerPackageInPortable {

  private ServerPackageInPortable() {}

  /** Reads server configuration. */
  public static boolean enabled(ArgosProperties properties) {
    return properties.integrations().enabled();
  }
}
