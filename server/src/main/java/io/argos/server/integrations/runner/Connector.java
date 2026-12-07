/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.spi.SqlSession;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Opens the monitoring session of a target ({@link JdbcConnector} in production, a fake in unit
 * tests).
 */
public interface Connector {

  /**
   * Opens a session.
   *
   * @param targetId the target (names its CA bundle files), or null for a dry connection test
   * @param serverVersion the last known server version (major.minor), or null
   * @throws OpenFailure with the classified reason
   */
  Session open(
      @Nullable UUID targetId, TargetSpec spec, String password, @Nullable String serverVersion)
      throws OpenFailure;

  /**
   * Whether a session still uses the driver the target would get now: the same candidate (the
   * automatic choice can change once the server version is known) of the same generation.
   */
  boolean current(Session session, TargetSpec spec, @Nullable String serverVersion);

  /** An open session. */
  interface Session extends SqlSession, AutoCloseable {

    /** The driver candidate id ({@code shipped} or a jar file name). */
    String driverId();

    /** The driver version, or null. */
    @Nullable String driverVersion();

    /** Session settings the server refused. */
    List<String> refusedSettings();

    /** Session settings the server version does not have. */
    List<String> unsupportedSettings();

    /** Sets the deadline of the following statements. */
    void deadline(@Nullable Instant deadline);

    /** Whether the session is open and answers. */
    boolean isValid();

    @Override
    void close();
  }

  /** A failed open. */
  final class OpenFailure extends Exception {
    private static final long serialVersionUID = 1L;

    private final transient FailureClassifier.Failure failure;
    private final @Nullable String driverId;

    public OpenFailure(FailureClassifier.Failure failure, @Nullable String driverId) {
      super(failure.reason(), null, false, false);
      this.failure = failure;
      this.driverId = driverId;
    }

    /** The classified failure. */
    public FailureClassifier.Failure failure() {
      return failure;
    }

    /** The driver that was tried last, or null when none could be selected. */
    public @Nullable String driverId() {
      return driverId;
    }
  }
}
