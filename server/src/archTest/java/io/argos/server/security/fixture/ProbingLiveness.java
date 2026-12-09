/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.fixture;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * A violating fixture of {@code LivenessNoProbeRulesTest} (T-SEC-130): a liveness judgement that
 * probes the application host itself, which ADR-0011 C-320 and SEC-129 forbid.
 */
public final class ProbingLiveness {

  private ProbingLiveness() {}

  /** Connects to the application's port: forbidden in the liveness code. */
  public static boolean reachable(String host, int port) {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress(host, port), 1_000);
      return true;
    } catch (IOException e) {
      return false;
    }
  }
}
