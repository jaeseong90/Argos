/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redisjedis;

import static net.bytebuddy.matcher.ElementMatchers.declaresMethod;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Arrays;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Redis commands through Jedis as outgoing-call steps and statistics (F-A16, ADR-0010 C-279 A (1)):
 * host {@code redis://host:port}, operation = the command name, keys and values not collected by
 * default ({@code redis.capture-key}). The steps feed the external-call screen, the application map
 * and the external-host alerts like any HTTP call ({@code Tracer.callStart}, {@code httpEnd}).
 *
 * <p>{@code redis.clients.jedis.Connection}, the socket of every Jedis client ({@code Jedis},
 * {@code JedisPool}, {@code JedisPooled}, {@code JedisCluster}, Spring Data's {@code
 * JedisConnection}):
 *
 * <ul>
 *   <li>the command funnel opens the step ({@link JedisSendAdvice}): {@code
 *       sendCommand(CommandArguments)} on Jedis 4 and later, {@code sendCommand(ProtocolCommand,
 *       byte[][])} on Jedis 3 (whose class has no {@code CommandArguments} variant; in Jedis 4 the
 *       older variant delegates to the funnel and is left alone);
 *   <li>{@code readProtocolWithCheckingBroken()}, the read of every reply, closes it ({@link
 *       JedisReadAdvice}).
 * </ul>
 *
 * Library types appear only in {@link JedisHelper}.
 */
public final class RedisJedisModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.REDIS_JEDIS;

  static final String CONNECTION = "redis.clients.jedis.Connection";
  static final String PROTOCOL_COMMAND = "redis.clients.jedis.commands.ProtocolCommand";
  static final String COMMAND_ARGUMENTS = "redis.clients.jedis.CommandArguments";

  @Override
  public String id() {
    return "redis-jedis";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(CONNECTION, PROTOCOL_COMMAND);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Arrays.<TypeInstrumentation>asList(new Jedis4Connection(), new Jedis3Connection());
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(RedisJedisModule.class, "JedisHelper");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {"redis.clients:jedis 3.8-7.4 (tested 3.8.0, 6.0.0, 7.4.1)"};
  }

  /** {@code sendCommand(CommandArguments)}, the funnel of Jedis 4 and later. */
  static ElementMatcher.Junction<MethodDescription> sendArguments() {
    return named("sendCommand")
        .and(takesArguments(1))
        .and(takesArgument(0, named(COMMAND_ARGUMENTS)));
  }

  /** {@code sendCommand(ProtocolCommand, byte[][])}, the funnel of Jedis 3. */
  static ElementMatcher.Junction<MethodDescription> sendProtocolCommand() {
    return named("sendCommand")
        .and(takesArguments(2))
        .and(takesArgument(0, named(PROTOCOL_COMMAND)))
        .and(takesArgument(1, byte[][].class));
  }

  /** {@code readProtocolWithCheckingBroken()}. */
  static ElementMatcher.Junction<MethodDescription> read() {
    return named("readProtocolWithCheckingBroken").and(takesArguments(0));
  }

  /** Base with a readable name for the agent's debug output. */
  abstract static class Named implements TypeInstrumentation {
    private final String name;

    Named(String name) {
      this.name = name;
    }

    @Override
    public String toString() {
      return "redis-jedis(" + name + ")";
    }
  }

  /** Jedis 4 and later: the class declares {@code sendCommand(CommandArguments)}. */
  static final class Jedis4Connection extends Named {
    Jedis4Connection() {
      super("Connection, Jedis 4+");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(CONNECTION).and(declaresMethod(sendArguments()));
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(sendArguments(), JedisSendAdvice.class.getName());
      transformer.applyAdvice(read(), JedisReadAdvice.class.getName());
    }
  }

  /** Jedis 3: no {@code CommandArguments} variant. */
  static final class Jedis3Connection extends Named {
    Jedis3Connection() {
      super("Connection, Jedis 3");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(CONNECTION).and(not(declaresMethod(sendArguments())));
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(sendProtocolCommand(), JedisSendAdvice.class.getName());
      transformer.applyAdvice(read(), JedisReadAdvice.class.getName());
    }
  }
}
