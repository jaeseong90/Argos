/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterSettings;
import com.mongodb.internal.connection.Cluster;
import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.net.ConnectException;
import java.util.List;

/**
 * A failed server selection of the sync driver as one failed outgoing-call step (F-A37, ADR-0010
 * C-281 (1)), injected into the class loader of the driver (10 §5.4): bootstrap API, JDK and driver
 * types only, no static state.
 *
 * <p>When no server answers (every server down or unreachable), the driver waits {@code
 * serverSelectionTimeoutMS} for one and throws before any command is sent, so the command listener
 * sees nothing. This step makes the wait visible: operation {@code (server selection)}, host the
 * first seed of the client ({@code mongodb://host:port}, or the SRV name of a {@code
 * mongodb+srv://} client), classified CONNECT_FAIL when the wait timed out, by the cause chain
 * otherwise.
 */
public final class MongoClusterHelper {
  /** Operation of the step of a failed server selection. */
  static final String SERVER_SELECTION = "(server selection)";

  private MongoClusterHelper() {}

  /**
   * {@link MongoSelectServerAdvice} enter: {@code {startNanos}} inside a transaction, else null.
   */
  public static long[] start() {
    try {
      return Argos.tracer().current() == null ? null : new long[] {System.nanoTime()};
    } catch (Throwable t) {
      Argos.tracer().moduleError(MongoModule.MODULE_ID, t);
      return null;
    }
  }

  /**
   * {@link MongoSelectServerAdvice} exit: records the failed selection of {@code cluster} that
   * began at {@code start[0]}; nothing when {@code error} is null (a server was selected).
   */
  public static void failed(Object cluster, long[] start, Throwable error) {
    if (error == null) {
      return;
    }
    try {
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      if (context == null) {
        return;
      }
      // A wait inside another wait (the same exception passing out of both) is one step.
      ContextStore<Throwable, Boolean> recorded = ContextStore.of(Throwable.class, Boolean.class);
      if (recorded.get(error) != null) {
        return;
      }
      recorded.put(error, Boolean.TRUE);
      long hostId = seedHostId(tracer, cluster);
      int seq = tracer.callStart(context, StepType.HTTP, hostId, SERVER_SELECTION, start[0]);
      tracer.httpEnd(context, seq, hostId, 0, classifiable(error), start[0], System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(MongoModule.MODULE_ID, t);
    }
  }

  /** The HOST id of the first seed of {@code cluster}: its SRV name, else its first host. */
  static long seedHostId(Tracer tracer, Object cluster) {
    if (cluster instanceof Cluster) {
      ClusterSettings settings = ((Cluster) cluster).getSettings();
      String srvHost = settings == null ? null : settings.getSrvHost();
      if (srvHost != null && !srvHost.isEmpty()) {
        return tracer.hostId(MongoCommandListenerHelper.SCHEME, srvHost, 0);
      }
      List<ServerAddress> hosts = settings == null ? null : settings.getHosts();
      if (hosts != null && !hosts.isEmpty() && hosts.get(0) != null) {
        return MongoCommandListenerHelper.hostId(tracer, hosts.get(0));
      }
    }
    return tracer.hostId(MongoCommandListenerHelper.SCHEME, "unknown", 0);
  }

  /**
   * A selection that timed out ({@code MongoTimeoutException}, also the client-side operation
   * timeout of 5.2 and later, by class name) found no reachable server: CONNECT_FAIL through a
   * {@code ConnectException} stand-in. Any other error (a closed client, an incompatible server) is
   * passed as it is.
   */
  static Throwable classifiable(Throwable error) {
    if (error.getClass().getName().endsWith("TimeoutException")) {
      return new ConnectException("no MongoDB server selectable");
    }
    return error;
  }
}
