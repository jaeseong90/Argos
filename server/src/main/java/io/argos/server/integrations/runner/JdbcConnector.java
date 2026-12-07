/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.jdbc.TargetConnection;
import io.argos.server.integrations.jdbc.TargetConnector;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.RowReader;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The production {@link Connector}: the driver of the {@link DriverRegistry} (the target's
 * selection, or the automatic order), the CA bundle files of {@link TrustFiles}, and {@link
 * TargetConnector}. With automatic selection and an unknown server version, a failure classified
 * {@code driver_incompatible} (ojdbc 23 against Oracle 11g, Connector/J 9 against MySQL 5.6) tries
 * the next candidate of the order; any other failure ends the attempt.
 */
public final class JdbcConnector implements Connector {

  private final DriverRegistry drivers;
  private final TrustFiles trust;
  private final TargetConnector connector;

  public JdbcConnector(DriverRegistry drivers, TrustFiles trust, Clock clock) {
    this.drivers = Objects.requireNonNull(drivers, "drivers");
    this.trust = Objects.requireNonNull(trust, "trust");
    this.connector = new TargetConnector(clock);
  }

  @Override
  public Session open(
      @Nullable UUID targetId, TargetSpec spec, String password, @Nullable String serverVersion)
      throws OpenFailure {
    TrustFiles.Trust files = null;
    UUID fileId = targetId == null ? UUID.randomUUID() : targetId;
    if (spec.caBundle() != null) {
      try {
        files = trust.materialize(fileId, spec.caBundle());
      } catch (IOException e) {
        throw new OpenFailure(
            new FailureClassifier.Failure(
                Reasons.UNKNOWN_ERROR,
                Reasons.hint(Reasons.UNKNOWN_ERROR),
                "the CA bundle files cannot be written (" + e.getClass().getSimpleName() + ")",
                true),
            null);
      }
    }
    try {
      List<DriverRegistry.DriverHandle> order;
      if (spec.driver() != null) {
        order = List.of(drivers.select(spec.vendor(), spec.driver(), serverVersion));
      } else {
        order = drivers.autoOrder(spec.vendor(), serverVersion);
        if (order.isEmpty()) {
          order = List.of(drivers.select(spec.vendor(), null, serverVersion));
        }
      }
      OpenFailure first = null;
      for (int i = 0; i < order.size(); i++) {
        DriverRegistry.DriverHandle handle = order.get(i);
        try {
          return new JdbcSession(connector.open(spec, password, handle, files), handle);
        } catch (SQLException | RuntimeException e) {
          FailureClassifier.Failure f =
              FailureClassifier.classify(
                  e, spec.vendor(), FailureClassifier.Stage.CONNECT, password);
          OpenFailure failure = new OpenFailure(f, handle.candidateId());
          if (first == null) {
            first = failure;
          }
          boolean tryNext =
              spec.driver() == null
                  && serverVersion == null
                  && Reasons.DRIVER_INCOMPATIBLE.equals(f.reason());
          if (!tryNext) {
            throw first;
          }
        }
      }
      throw Objects.requireNonNull(first);
    } catch (DriverRegistry.DriverUnavailableException e) {
      throw new OpenFailure(
          new FailureClassifier.Failure(e.reason(), Reasons.hint(e.reason()), e.detail(), true),
          spec.driver());
    } finally {
      if (targetId == null && spec.caBundle() != null) {
        trust.delete(TrustFiles.base(fileId, spec.caBundle()));
      }
    }
  }

  @Override
  public boolean current(Session session, TargetSpec spec, @Nullable String serverVersion) {
    if (!(session instanceof JdbcSession s)) {
      return false;
    }
    try {
      DriverRegistry.DriverHandle now = drivers.select(spec.vendor(), spec.driver(), serverVersion);
      return now.candidateId().equals(s.handle.candidateId())
          && now.generation() == s.handle.generation();
    } catch (DriverRegistry.DriverUnavailableException e) {
      return false;
    }
  }

  /** A session over a {@link TargetConnection}. */
  private static final class JdbcSession implements Session {
    private final TargetConnector.Opened opened;
    private final DriverRegistry.DriverHandle handle;

    JdbcSession(TargetConnector.Opened opened, DriverRegistry.DriverHandle handle) {
      this.opened = opened;
      this.handle = handle;
    }

    @Override
    public Vendor vendor() {
      return opened.connection().vendor();
    }

    @Override
    public <T> List<T> query(FixedSql sql, int maxRows, RowReader<T> reader, Object... parameters)
        throws SQLException {
      return opened.connection().query(sql, maxRows, reader, parameters);
    }

    @Override
    public String productVersion() throws SQLException {
      return opened.connection().productVersion();
    }

    @Override
    public String driverId() {
      return handle.candidateId();
    }

    @Override
    public @Nullable String driverVersion() {
      return handle.version();
    }

    @Override
    public List<String> refusedSettings() {
      return opened.refusedSettings();
    }

    @Override
    public List<String> unsupportedSettings() {
      return opened.unsupportedSettings();
    }

    @Override
    public void deadline(@Nullable Instant deadline) {
      opened.connection().deadline(deadline);
    }

    @Override
    public boolean isValid() {
      return opened.connection().isValid();
    }

    @Override
    public void close() {
      opened.connection().close();
    }
  }
}
