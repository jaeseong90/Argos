/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redisjedis;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.CallDepth;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import redis.clients.jedis.CommandArguments;
import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisSocketFactory;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.commands.ProtocolCommand;

/**
 * Records Jedis commands as outgoing-call steps (F-A16, ADR-0010 C-279 A (1)), injected into the
 * class loader of Jedis (10 §5.4): bootstrap API, JDK and Jedis types only, no static state. Only
 * API that Jedis 3.8 and 7.x share is used on the Jedis 3 path ({@code ProtocolCommand.getRaw},
 * {@code DefaultJedisSocketFactory.getHostAndPort}); {@code CommandArguments} only on the Jedis 4
 * path.
 *
 * <ul>
 *   <li>Host: {@code redis://host:port} of the connection's {@code DefaultJedisSocketFactory}
 *       (pools, {@code JedisPooled}, Sentinel and cluster connections use it), {@code
 *       redis://unknown} for another socket factory.
 *   <li>Operation: the command name; with {@code redis.capture-key} the first key name of a Jedis 4
 *       and later command (Jedis 3 does not tell keys from other arguments, so it records the name
 *       only), at most {@value #MAX_KEY_CHARS} characters. Values are never read.
 *   <li>Steps: an {@code HTTP} (external call) step from sending a command to reading its reply. A
 *       connection serves one thread at a time, so the pending step waits on the connection in two
 *       {@code ContextStore}s (weak keys) and the next reply read on it closes it. A pipelined
 *       command (sent before the previous reply was read) closes the pending step when it is sent:
 *       every command is counted, a pipelined command's time is its hand-over time.
 * </ul>
 */
public final class JedisHelper {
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

  private JedisHelper() {}

  /**
   * {@link JedisSendAdvice} enter: counts the send ({@code CallDepth.REDIS}) and, for the outermost
   * one, closes a step still pending on {@code connection} and opens the step of {@code command}
   * ({@code CommandArguments} or {@code ProtocolCommand}) in the current thread's transaction.
   * Returns a non-null marker that {@link #sent} pairs with.
   */
  public static Object send(Object connection, Object command, Object socketFactory) {
    if (CallDepth.enter(CallDepth.REDIS) != 1) {
      return true;
    }
    try {
      if (!(connection instanceof Connection)) {
        return true;
      }
      Connection key = (Connection) connection;
      long now = System.nanoTime();
      finish(key, null, now);
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      if (context == null) {
        return true;
      }
      long hostId = hostId(tracer, socketFactory);
      String operation = operation(command, tracer.redisCaptureKey());
      int seq = tracer.callStart(context, StepType.HTTP, hostId, operation, now);
      // The context first: whoever finds the call array also finds its context.
      ContextStore.of(Connection.class, TraceContext.class).put(key, context);
      ContextStore.of(Connection.class, long[].class).put(key, new long[] {seq, hostId, now});
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisJedisModule.MODULE_ID, t);
    }
    return true;
  }

  /**
   * {@link JedisSendAdvice} exit: ends the count of {@link #send}; when the outermost send threw,
   * the pending step closes with {@code error}.
   */
  public static void sent(Object connection, Throwable error) {
    if (CallDepth.exit(CallDepth.REDIS) != 0 || error == null) {
      return;
    }
    reply(connection, error);
  }

  /**
   * {@link JedisReadAdvice}, and a failed send: the pending step of {@code connection} closes, with
   * {@code error} when the read or the send threw. A read inside a send (the handshake of a lazily
   * connecting connection) leaves the pending step alone.
   */
  public static void reply(Object connection, Throwable error) {
    try {
      if (connection instanceof Connection && CallDepth.depth(CallDepth.REDIS) == 0) {
        finish((Connection) connection, error, System.nanoTime());
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(RedisJedisModule.MODULE_ID, t);
    }
  }

  /** Closes the pending step of {@code connection} once (the first caller removes it). */
  static void finish(Connection connection, Throwable error, long endNanos) {
    long[] call = ContextStore.of(Connection.class, long[].class).remove(connection);
    if (call == null) {
      return;
    }
    TraceContext context = ContextStore.of(Connection.class, TraceContext.class).remove(connection);
    Argos.tracer().httpEnd(context, (int) call[0], call[1], 0, error, call[2], endNanos);
  }

  /** The host id of a {@code DefaultJedisSocketFactory}, {@code redis://unknown} otherwise. */
  static long hostId(Tracer tracer, Object socketFactory) {
    if (socketFactory instanceof DefaultJedisSocketFactory) {
      HostAndPort address = ((DefaultJedisSocketFactory) socketFactory).getHostAndPort();
      if (address != null && address.getHost() != null) {
        long id = tracer.hostId(SCHEME, address.getHost(), address.getPort());
        if (id != 0) {
          return id;
        }
      }
    }
    return tracer.hostId(SCHEME, UNKNOWN_HOST, 0);
  }

  /** The operation text of {@code command} (see the class comment). */
  static String operation(Object command, boolean captureKey) {
    if (command instanceof ProtocolCommand) {
      // Jedis 3: sendCommand(ProtocolCommand, byte[]...); its arguments carry no key marker.
      String name = commandName(((ProtocolCommand) command).getRaw());
      return name == null ? "COMMAND" : name;
    }
    return arguments(command, captureKey);
  }

  /** Jedis 4 and later: the {@code CommandArguments} of {@code sendCommand}. */
  static String arguments(Object command, boolean captureKey) {
    if (!(command instanceof CommandArguments)) {
      return "COMMAND";
    }
    CommandArguments args = (CommandArguments) command;
    ProtocolCommand type = args.getCommand();
    String name = type == null ? null : commandName(type.getRaw());
    if (name == null) {
      name = "COMMAND";
    }
    if (!captureKey) {
      return name;
    }
    String key = null;
    try {
      List<Object> keys = args.getKeys();
      key = keys == null || keys.isEmpty() ? null : keyText(keys.get(0));
    } catch (LinkageError e) {
      // A Jedis 4 release before getKeys(): the name only.
    }
    return key == null ? name : name + " " + key;
  }

  /**
   * The command name: ASCII letters, digits, {@code _}, {@code -}, {@code .} and spaces, upper
   * case, at most {@value #MAX_NAME_CHARS} characters; null when nothing remains.
   */
  static String commandName(byte[] raw) {
    if (raw == null) {
      return null;
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length, MAX_NAME_CHARS));
    for (int i = 0; i < raw.length && out.length() < MAX_NAME_CHARS; i++) {
      char c = (char) (raw[i] & 0xFF);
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
   * The name of a key object ({@code String} or {@code byte[]}, UTF-8, at most {@value
   * #MAX_KEY_BYTES} bytes), control characters as {@code ?}, at most {@value #MAX_KEY_CHARS}
   * characters; null for anything else or an empty key.
   */
  static String keyText(Object key) {
    String text;
    if (key instanceof String) {
      text = (String) key;
    } else if (key instanceof byte[]) {
      byte[] bytes = (byte[]) key;
      text = new String(bytes, 0, Math.min(bytes.length, MAX_KEY_BYTES), StandardCharsets.UTF_8);
    } else {
      return null;
    }
    if (text.isEmpty()) {
      return null;
    }
    StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_KEY_CHARS));
    for (int i = 0; i < text.length() && out.length() < MAX_KEY_CHARS; i++) {
      char c = text.charAt(i);
      out.append(Character.isISOControl(c) ? '?' : c);
    }
    return out.toString();
  }
}
