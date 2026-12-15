/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import io.argos.server.hostagent.HostAgentConfigRenderer;
import io.argos.server.hostagent.HostAgentConfigRenderer.Options;
import org.jspecify.annotations.Nullable;

/**
 * The renderer options of a collection profile (docs/27 section 3.3.11): what the host's sync
 * script renders from the profile's options with its own installation settings (collector address,
 * CA, TLS, EC2 detector) in remote mode at the profile's version.
 */
public final class HostSettingsRendering {

  private HostSettingsRendering() {}

  /**
   * The options of {@code collection} for a host installed with these installation settings.
   *
   * @param collection the profile's collection choices
   * @param server the collector address (host:port)
   * @param caFile the CA file path, or null
   * @param serverName the TLS server name, or null
   * @param plaintext whether TLS is off
   * @param ec2 whether the EC2 detector is on
   * @param version the profile version ({@code argos.settings.version})
   */
  public static Options options(
      HostSettingsOptions.Collection collection,
      String server,
      @Nullable String caFile,
      @Nullable String serverName,
      boolean plaintext,
      boolean ec2,
      int version) {
    return new Options(
        server,
        collection.env(),
        HostAgentConfigRenderer.COLLECTOR_VERSION,
        caFile,
        serverName,
        plaintext,
        ec2,
        collection.processes(),
        collection.nginxUrls(),
        collection.logs(),
        new HostAgentConfigRenderer.Extras(
            collection.topProcesses(),
            collection.httpChecks(),
            collection.customOtlp(),
            collection.customStatsdPort(),
            version,
            "remote"));
  }
}
