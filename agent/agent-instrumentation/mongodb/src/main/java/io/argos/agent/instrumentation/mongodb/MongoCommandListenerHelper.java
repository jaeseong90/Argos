/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import com.mongodb.MongoClientSettings;
import com.mongodb.ServerAddress;
import com.mongodb.connection.ConnectionDescription;
import com.mongodb.event.CommandFailedEvent;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.event.CommandSucceededEvent;
import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.net.SocketTimeoutException;
import java.util.List;
import org.bson.BsonDocument;
import org.bson.BsonValue;

/**
 * The agent's MongoDB command listener (F-A37, ADR-0010 C-281 (1)), injected into the class loader
 * of the driver (10 §5.4) and added to every client's settings by {@link #install}. The driver
 * calls it on the thread that sends the command (the application thread of the sync driver): one
 * command, one outgoing-call step ({@link StepType#HTTP}, the external-call step, like a Redis
 * command) and one external-call statistic of {@code mongodb://host:port}, the server the command
 * went to.
 *
 * <ul>
 *   <li>Operation: {@code <command> <collection>} ({@code find orders}, {@code insert orders},
 *       {@code getMore orders}), the command name alone when the command names no collection
 *       ({@code listCollections}, {@code ping}, {@code createUser}). Only the string value of the
 *       command's own key (and of {@code collection} for {@code getMore}) is read: filters,
 *       documents, values and update specifications never are. For security-sensitive commands
 *       (authentication, user management) the driver hands an empty document anyway.
 *   <li>Outcome: {@code commandSucceeded} closes the step, {@code commandFailed} fails it (a socket
 *       read timeout, a client-side operation timeout and the server's {@code maxTimeMS} are
 *       TIMEOUT, a connection the driver could not open CONNECT_FAIL by the cause chain, a server
 *       error OTHER).
 *   <li>The open step waits on the connection's description (a connection serves one command at a
 *       time), with the transaction it belongs to, so that an end on another thread still closes
 *       it.
 * </ul>
 *
 * Outside a transaction nothing is recorded. An agent failure is counted ({@code
 * Tracer.moduleError}); the driver's command proceeds as if the agent were absent. No static state.
 */
public final class MongoCommandListenerHelper implements CommandListener {
  /** Scheme of the host text (ADR-0010 C-281 (1)). */
  static final String SCHEME = "mongodb";

  /** Characters of a collection name in the operation at most (namespaces are 255 bytes). */
  static final int MAX_COLLECTION_CHARS = 255;

  /** Characters of a command name at most (driver command names are short). */
  static final int MAX_COMMAND_CHARS = 64;

  /**
   * {@link MongoSettingsBuildAdvice}: adds a listener to {@code builder} unless {@code listeners}
   * (the builder's list) holds one of this loader's listeners already.
   */
  public static void install(Object builder, Object listeners) {
    try {
      if (!(builder instanceof MongoClientSettings.Builder)) {
        return;
      }
      if (listeners instanceof List) {
        for (Object listener : (List<?>) listeners) {
          if (listener instanceof MongoCommandListenerHelper) {
            return;
          }
        }
      }
      ((MongoClientSettings.Builder) builder).addCommandListener(new MongoCommandListenerHelper());
    } catch (Throwable t) {
      Argos.tracer().moduleError(MongoModule.MODULE_ID, t);
    }
  }

  @Override
  public void commandStarted(CommandStartedEvent event) {
    if (Argos.skip(MongoModule.MODULE_ID)) {
      return;
    }
    try {
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      ConnectionDescription description = event.getConnectionDescription();
      if (context == null || description == null) {
        return;
      }
      long startNanos = System.nanoTime();
      long hostId = hostId(tracer, description.getServerAddress());
      String operation = operation(event.getCommandName(), event.getCommand());
      int seq = tracer.callStart(context, StepType.HTTP, hostId, operation, startNanos);
      ContextStore.of(ConnectionDescription.class, long[].class)
          .put(description, new long[] {event.getRequestId(), seq, hostId, startNanos});
      ContextStore.of(ConnectionDescription.class, TraceContext.class).put(description, context);
    } catch (Throwable t) {
      Argos.tracer().moduleError(MongoModule.MODULE_ID, t);
    }
  }

  @Override
  public void commandSucceeded(CommandSucceededEvent event) {
    end(event.getConnectionDescription(), event.getRequestId(), null);
  }

  @Override
  public void commandFailed(CommandFailedEvent event) {
    end(event.getConnectionDescription(), event.getRequestId(), event.getThrowable());
  }

  /** Closes the step that waits on {@code description} for command {@code requestId}. */
  static void end(ConnectionDescription description, int requestId, Throwable error) {
    try {
      if (description == null) {
        return;
      }
      ContextStore<ConnectionDescription, long[]> calls =
          ContextStore.of(ConnectionDescription.class, long[].class);
      long[] call = calls.get(description);
      if (call == null || call[0] != requestId) {
        return;
      }
      calls.remove(description);
      TraceContext context =
          ContextStore.of(ConnectionDescription.class, TraceContext.class).remove(description);
      Argos.tracer()
          .httpEnd(
              context, (int) call[1], call[2], 0, classifiable(error), call[3], System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(MongoModule.MODULE_ID, t);
    }
  }

  /** The HOST id of {@code mongodb://host:port}, kept per server address. */
  static long hostId(Tracer tracer, ServerAddress address) {
    if (address == null) {
      return tracer.hostId(SCHEME, "unknown", 0);
    }
    ContextStore<ServerAddress, Long> ids = ContextStore.of(ServerAddress.class, Long.class);
    Long known = ids.get(address);
    if (known != null) {
      return known.longValue();
    }
    long id = tracer.hostId(SCHEME, address.getHost(), address.getPort());
    if (id != 0) {
      ids.put(address, Long.valueOf(id));
    }
    return id;
  }

  /**
   * {@code <command> <collection>}: the collection is the string value of the command's own key
   * ({@code {find: "orders", filter: ...}}), or of {@code collection} for {@code getMore}; the
   * command name alone otherwise. Nothing else of {@code command} is read.
   */
  static String operation(String commandName, BsonDocument command) {
    if (commandName == null || commandName.isEmpty()) {
      return null;
    }
    String name = clean(commandName, MAX_COMMAND_CHARS);
    if (command == null || command.isEmpty()) {
      return name;
    }
    BsonValue value = command.get(commandName);
    if ((value == null || !value.isString()) && "getMore".equals(commandName)) {
      value = command.get("collection");
    }
    if (value == null || !value.isString()) {
      return name;
    }
    String collection = value.asString().getValue();
    return collection == null || collection.isEmpty()
        ? name
        : name + " " + clean(collection, MAX_COLLECTION_CHARS);
  }

  /** {@code text} cut at {@code max} characters, control characters as {@code ?}. */
  static String clean(String text, int max) {
    int length = Math.min(text.length(), max);
    StringBuilder out = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      char c = text.charAt(i);
      out.append(c < 0x20 || c == 0x7f ? '?' : c);
    }
    return out.toString();
  }

  /**
   * The error the tracer classifies: the driver's timeouts ({@code
   * MongoSocketReadTimeoutException}, {@code MongoOperationTimeoutException}, {@code
   * MongoExecutionTimeoutException}, by class name) are TIMEOUT through a {@code
   * SocketTimeoutException} stand-in; any other error is passed as it is (a {@code
   * ConnectException} in the cause chain is CONNECT_FAIL, the rest OTHER).
   */
  static Throwable classifiable(Throwable error) {
    if (error != null && error.getClass().getName().endsWith("TimeoutException")) {
      return new SocketTimeoutException("timeout");
    }
    return error;
  }
}
