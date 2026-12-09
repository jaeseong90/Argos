/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.runner.Backoff;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

/**
 * Target down and back for the DBM collector ITs (T-SV-435 to T-SV-437, like PostgreSQL's
 * T-SV-198): the container is stopped and started through Docker (its host port may change), and
 * the checks every engine shares: the runner replaces the old session (a broken connection, or a
 * timeout after which the session is invalid), a new connection while the server is down fails at
 * connect (the runner's backoff), no password in either, and the first metrics after the restart
 * have no negative increase and no series twice.
 */
public final class DbmRestart {
  private DbmRestart() {}

  /** Reasons a lost or refused connection is classified as. */
  public static final Set<String> NETWORK_REASONS =
      Set.of(
          Reasons.NETWORK_ERROR,
          Reasons.CONNECT_REFUSED,
          Reasons.CONNECT_TIMEOUT,
          Reasons.SERVER_UNAVAILABLE,
          Reasons.UNKNOWN_ERROR);

  /** Stops the container (the server shuts down; its port goes away). */
  public static void stop(GenericContainer<?> c, Duration timeout) {
    DockerClient docker = DockerClientFactory.instance().client();
    docker.stopContainerCmd(c.getContainerId()).withTimeout((int) timeout.toSeconds()).exec();
  }

  /** Starts the stopped container and returns the host port of {@code containerPort}. */
  public static int start(GenericContainer<?> c, int containerPort) throws InterruptedException {
    DockerClient docker = DockerClientFactory.instance().client();
    docker.startContainerCmd(c.getContainerId()).exec();
    long end = System.nanoTime() + Duration.ofMinutes(1).toNanos();
    while (true) {
      InspectContainerResponse info = docker.inspectContainerCmd(c.getContainerId()).exec();
      Ports.Binding[] b =
          info.getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(containerPort));
      if (b != null && b.length > 0 && b[0].getHostPortSpec() != null) {
        return Integer.parseInt(b[0].getHostPortSpec());
      }
      if (System.nanoTime() > end) {
        throw new IllegalStateException("no host port after the start");
      }
      Thread.sleep(250);
    }
  }

  /**
   * The failure of a query on the old session after the server stopped, as the runner sees it:
   * either a broken connection (the server closed it or the socket was reset: the runner closes the
   * session and tries again after {@link Backoff#FIRST}), or, when nothing reached the client (a
   * host that vanished, a port proxy that keeps the socket open), a query timeout after which the
   * session is no longer valid, so the runner's check before the next run ({@code Session.isValid},
   * one second) closes it and connects again. No password in either.
   */
  public static FailureClassifier.Failure assertLost(
      Throwable failure, Vendor vendor, String password, Connector.Session old) {
    FailureClassifier.Failure f =
        FailureClassifier.classify(failure, vendor, FailureClassifier.Stage.QUERY, password);
    if (f.connectionBroken()) {
      assertThat(f.reason()).as(String.valueOf(f)).isIn(NETWORK_REASONS);
    } else {
      assertThat(f.reason()).as("not broken, so a timeout: " + f).isEqualTo(Reasons.QUERY_TIMEOUT);
      assertThat(old.isValid()).as("the runner replaces a session that does not answer").isFalse();
    }
    assertThat(String.valueOf(f.detail())).doesNotContain(password);
    assertThat(String.valueOf(failure)).doesNotContain(password);
    return f;
  }

  /**
   * A connection attempt while the server is down: refused at connect, broken (the runner backs
   * off: 5 seconds first, at most 5 minutes), no password in it.
   */
  public static FailureClassifier.Failure assertDown(
      Connector.OpenFailure failure, String password) {
    FailureClassifier.Failure f = failure.failure();
    assertThat(f.connectionBroken()).as(String.valueOf(f)).isTrue();
    assertThat(f.reason()).as(String.valueOf(f)).isIn(NETWORK_REASONS);
    assertThat(String.valueOf(f.detail())).doesNotContain(password);
    assertThat(Backoff.after(1, RandomGenerator.getDefault()))
        .isGreaterThanOrEqualTo(Backoff.FIRST.dividedBy(2))
        .isLessThanOrEqualTo(Backoff.MAX);
    return f;
  }

  /** No counter decreases (a reset gives no point) and no series twice in a batch. */
  public static void assertCleanBatch(List<MetricPoint> batch) {
    assertThat(batch).isNotEmpty();
    Set<List<Object>> seen = new HashSet<>();
    for (MetricPoint p : batch) {
      if (p.kind() == MetricKind.COUNTER) {
        assertThat(p.value()).as(p.name() + " " + p.labels()).isGreaterThanOrEqualTo(0.0);
      }
      assertThat(seen.add(List.of(p.name(), p.labels())))
          .as("one point per series: " + p.name() + " " + p.labels())
          .isTrue();
    }
  }
}
