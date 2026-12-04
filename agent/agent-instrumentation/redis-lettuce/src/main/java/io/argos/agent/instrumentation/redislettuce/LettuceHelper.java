/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import io.lettuce.core.AbstractRedisAsyncCommands;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.DecoratedCommand;
import io.lettuce.core.protocol.ProtocolKeyword;
import io.lettuce.core.protocol.RedisCommand;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Records Lettuce commands as outgoing-call steps (F-A16, ADR-0010 C-279 A (1)), injected into the
 * class loader of Lettuce (10 §5.4): bootstrap API, JDK and Lettuce types only, no static state.
 *
 * <ul>
 *   <li>Host: {@code redis://host:port} of the {@code RedisURI} a connection was opened with
 *       ({@link #connected}, kept on the connection in a {@code ContextStore}); for a Sentinel URI
 *       the first sentinel's address; {@code redis://unknown} for a connection that was not opened
 *       through {@code connectStatefulAsync} (the wrapper connection of Master/Replica).
 *   <li>Operation: the command name ({@code GET}, {@code SET}); with {@code redis.capture-key} the
 *       name of the command's first key after it (at most {@value #MAX_KEY_CHARS} characters,
 *       control characters replaced). Values and other arguments are never read.
 *   <li>Steps: an {@code HTTP} (external call) step from {@code dispatch} to the completion of the
 *       command's future, or to the exception of {@code dispatch}. The command, its transaction and
 *       {@code {seq, hostId, startNanos}} wait in two {@code ContextStore}s keyed by the command
 *       that {@code dispatch} received (weak keys); the first completion removes them, so a step
 *       ends once. An error reply is {@code OTHER}, a timeout or a cancellation {@code TIMEOUT}, a
 *       refused connection {@code CONNECT_FAIL} (by the cause chain).
 * </ul>
 *
 * Nothing here throws into the application; the advice suppresses and every failure of the agent is
 * counted ({@code Tracer.moduleError}).
 */
public final class LettuceHelper {
  /** Scheme of the host text (ADR-0010 C-279 A (1)). */
  static final String SCHEME = "redis";

  /** Host of a connection whose address is not known. */
  static final String UNKNOWN_HOST = "unknown";

  /** Characters of a command name at most. */
  static final int MAX_NAME_CHARS = 32;

  /** Characters of a captured key name at most. */
  static final int MAX_KEY_CHARS = 128;

  /** Bytes of a key decoded at most. */
  static final int MAX_KEY_BYTES = 512;

  private LettuceHelper() {}

  /** {@link LettuceConnectAdvice}: {@code connection} is opened to the address of {@code uri}. */
  @SuppressWarnings("rawtypes")
  public static void connected(Object connection, Object uri) {
    try {
      if (!(connection instanceof StatefulConnection) || !(uri instanceof RedisURI)) {
        return;
      }
      RedisURI redisUri = (RedisURI) uri;
      String host = redisUri.getHost();
      int port = redisUri.getPort();
      if (host == null || host.isEmpty()) {
        List<RedisURI> sentinels = redisUri.getSentinels();
        if (sentinels != null && !sentinels.isEmpty() && sentinels.get(0) != null) {
          host = sentinels.get(0).getHost();
          port = sentinels.get(0).getPort();
        } else if (redisUri.getSocket() != null) {
          host = "localhost";
          port = 0;
        }
      }
      long hostId = Argos.tracer().hostId(SCHEME, host, port);
      if (hostId != 0) {
        ContextStore.of(StatefulConnection.class, Long.class)
            .put((StatefulConnection) connection, Long.valueOf(hostId));
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisLettuceModule.MODULE_ID, t);
    }
  }

  /**
   * {@link LettuceDispatchAdvice} enter: opens the step of {@code command} in the current thread's
   * transaction; returns the command (the key of its pending step) or null when nothing was opened.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  public static Object start(Object commands, Object command) {
    try {
      if (!(command instanceof RedisCommand)) {
        return null;
      }
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      if (context == null) {
        return null;
      }
      RedisCommand cmd = (RedisCommand) command;
      long hostId = hostId(tracer, commands);
      String operation = operation(cmd, tracer.redisCaptureKey());
      long startNanos = System.nanoTime();
      int seq = tracer.callStart(context, StepType.HTTP, hostId, operation, startNanos);
      // The context first: whoever finds the call array also finds its context.
      ContextStore.of(RedisCommand.class, TraceContext.class).put(cmd, context);
      ContextStore.of(RedisCommand.class, long[].class)
          .put(cmd, new long[] {seq, hostId, startNanos});
      return cmd;
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisLettuceModule.MODULE_ID, t);
      return null;
    }
  }

  /** {@link LettuceCompleteAdvice}: the reply of {@code command} arrived (maybe an error reply). */
  @SuppressWarnings("rawtypes")
  public static void completed(Object command) {
    try {
      Object key = pending(command);
      if (key == null) {
        return;
      }
      Throwable error = null;
      if (command instanceof RedisCommand) {
        RedisCommand cmd = (RedisCommand) command;
        if (cmd.getOutput() != null && cmd.getOutput().hasError()) {
          // Only the class name is read (OTHER); the reply text is never kept.
          error = new IllegalStateException("Redis error reply");
        }
      }
      finish(key, error);
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisLettuceModule.MODULE_ID, t);
    }
  }

  /** {@link LettuceFailAdvice}: {@code command} failed with {@code error}. */
  public static void failed(Object command, Throwable error) {
    try {
      Object key = pending(command);
      if (key != null) {
        finish(key, classifiable(error));
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisLettuceModule.MODULE_ID, t);
    }
  }

  /** {@link LettuceCancelAdvice}: {@code command} was cancelled (a synchronous call timed out). */
  public static void cancelled(Object command) {
    try {
      Object key = pending(command);
      if (key != null) {
        finish(key, new SocketTimeoutException("cancelled"));
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisLettuceModule.MODULE_ID, t);
    }
  }

  /** {@link LettuceDispatchAdvice} exit: {@code dispatch} threw {@code error}. */
  public static void end(Object started, Throwable error) {
    try {
      finish(started, classifiable(error));
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisLettuceModule.MODULE_ID, t);
    }
  }

  /**
   * The key of the pending step of {@code command}: the command itself, or the command it decorates
   * ({@code dispatch} wraps the command it receives in an {@code AsyncCommand}); null when there is
   * none.
   */
  @SuppressWarnings("rawtypes")
  static Object pending(Object command) {
    if (!(command instanceof RedisCommand)) {
      return null;
    }
    ContextStore<RedisCommand, long[]> calls = ContextStore.of(RedisCommand.class, long[].class);
    if (calls.get((RedisCommand) command) != null) {
      return command;
    }
    if (command instanceof DecoratedCommand) {
      Object inner = ((DecoratedCommand) command).getDelegate();
      if (inner instanceof RedisCommand && calls.get((RedisCommand) inner) != null) {
        return inner;
      }
    }
    return null;
  }

  /** Closes the pending step of {@code key} once (the first caller removes it). */
  @SuppressWarnings("rawtypes")
  static void finish(Object key, Throwable error) {
    if (!(key instanceof RedisCommand)) {
      return;
    }
    RedisCommand cmd = (RedisCommand) key;
    long[] call = ContextStore.of(RedisCommand.class, long[].class).remove(cmd);
    if (call == null) {
      return;
    }
    TraceContext context = ContextStore.of(RedisCommand.class, TraceContext.class).remove(cmd);
    Argos.tracer().httpEnd(context, (int) call[0], call[1], 0, error, call[2], System.nanoTime());
  }

  /** The host id of the connection behind {@code commands} ({@code redis://unknown} otherwise). */
  @SuppressWarnings("rawtypes")
  static long hostId(Tracer tracer, Object commands) {
    if (commands instanceof AbstractRedisAsyncCommands) {
      StatefulConnection connection = ((AbstractRedisAsyncCommands) commands).getConnection();
      Long known =
          connection == null
              ? null
              : ContextStore.of(StatefulConnection.class, Long.class).get(connection);
      if (known != null) {
        return known.longValue();
      }
    }
    return tracer.hostId(SCHEME, UNKNOWN_HOST, 0);
  }

  /** The operation text of {@code command} (see the class comment). */
  @SuppressWarnings("rawtypes")
  static String operation(RedisCommand command, boolean captureKey) {
    ProtocolKeyword type = command.getType();
    // toString(), not name(): Lettuce 6.5 and 6.6 have no ProtocolKeyword.name() (6.1 has it
    // abstract, 7.x as a default that returns toString()); every version's toString() is the name.
    String name = type == null ? null : commandName(type.toString());
    if (name == null) {
      name = "COMMAND";
    }
    if (!captureKey) {
      return name;
    }
    CommandArgs args = command.getArgs();
    ByteBuffer key = args == null ? null : args.getFirstEncodedKey();
    String text = key == null ? null : keyText(key);
    return text == null ? name : name + " " + text;
  }

  /**
   * The command name: letters, digits, {@code _}, {@code -}, {@code .} and spaces, upper case, at
   * most {@value #MAX_NAME_CHARS} characters; null when nothing remains.
   */
  static String commandName(String raw) {
    if (raw == null) {
      return null;
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_NAME_CHARS));
    for (int i = 0; i < raw.length() && out.length() < MAX_NAME_CHARS; i++) {
      char c = raw.charAt(i);
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '_'
          || c == '-'
          || c == '.'
          || c == ' ') {
        out.append(c);
      }
    }
    String name = out.toString().trim();
    return name.isEmpty() ? null : name.toUpperCase(Locale.ROOT);
  }

  /**
   * The key name of an encoded key (UTF-8, at most {@value #MAX_KEY_BYTES} bytes read through a
   * duplicate, so the command's buffer is not moved), control characters as {@code ?}, at most
   * {@value #MAX_KEY_CHARS} characters; null for an empty key.
   */
  static String keyText(ByteBuffer key) {
    ByteBuffer view = key.duplicate();
    int length = Math.min(view.remaining(), MAX_KEY_BYTES);
    if (length <= 0) {
      return null;
    }
    byte[] bytes = new byte[length];
    view.get(bytes);
    String text = new String(bytes, StandardCharsets.UTF_8);
    StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_KEY_CHARS));
    for (int i = 0; i < text.length() && out.length() < MAX_KEY_CHARS; i++) {
      char c = text.charAt(i);
      out.append(Character.isISOControl(c) ? '?' : c);
    }
    return out.toString();
  }

  /**
   * The error the tracer classifies: a Lettuce timeout ({@code RedisCommandTimeoutException}, by
   * its class name, TIMEOUT for C-223 (3)) becomes a {@code SocketTimeoutException} stand-in; any
   * other error is passed as it is (a refused connection is CONNECT_FAIL through its cause).
   */
  static Throwable classifiable(Throwable error) {
    if (error != null && error.getClass().getName().endsWith("TimeoutException")) {
      return new SocketTimeoutException("timeout");
    }
    return error;
  }
}
