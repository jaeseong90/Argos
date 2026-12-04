/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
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
 * Redis commands through Lettuce as outgoing-call steps and statistics (F-A16, ADR-0010 C-279 A
 * (1)): host {@code redis://host:port}, operation = the command name, keys and values not collected
 * by default ({@code redis.capture-key}). The steps feed the external-call screen, the application
 * map and the external-host alerts like any HTTP call ({@code Tracer.callStart}, {@code httpEnd}).
 *
 * <ul>
 *   <li>{@code RedisClient} and {@code RedisClusterClient} {@code connectStatefulAsync(connection,
 *       endpoint, redisURI, ...)}: the address of the connection ({@link LettuceConnectAdvice});
 *   <li>{@code AbstractRedisAsyncCommands.dispatch(RedisCommand)}: every command of the
 *       asynchronous and the synchronous API opens its step ({@link LettuceDispatchAdvice});
 *   <li>{@code AsyncCommand.completeResult()}, {@code completeExceptionally(Throwable)}, {@code
 *       cancel(boolean)}: the command completed, so its step closes before the future wakes a
 *       waiting thread ({@link LettuceCompleteAdvice}, {@link LettuceFailAdvice}, {@link
 *       LettuceCancelAdvice}).
 * </ul>
 *
 * The reactive API ({@code RedisReactiveCommands}, Spring Data's reactive templates) dispatches its
 * commands elsewhere and is not recorded. Library types appear only in {@link LettuceHelper}.
 */
public final class RedisLettuceModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.REDIS_LETTUCE;

  static final String ASYNC_COMMANDS = "io.lettuce.core.AbstractRedisAsyncCommands";
  static final String ASYNC_COMMAND = "io.lettuce.core.protocol.AsyncCommand";
  static final String REDIS_COMMAND = "io.lettuce.core.protocol.RedisCommand";
  static final String REDIS_URI = "io.lettuce.core.RedisURI";

  /** The clients that connect a stateful connection to a {@code RedisURI}. */
  static final String[] CLIENTS = {
    "io.lettuce.core.RedisClient", "io.lettuce.core.cluster.RedisClusterClient"
  };

  @Override
  public String id() {
    return "redis-lettuce";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(ASYNC_COMMANDS, ASYNC_COMMAND, REDIS_URI);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Arrays.<TypeInstrumentation>asList(new Clients(), new AsyncCommands(), new Commands());
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(RedisLettuceModule.class, "LettuceHelper");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {"io.lettuce:lettuce-core 6.1-7.5 (tested 6.1.10, 6.6.0, 7.5.2)"};
  }

  /** {@code connectStatefulAsync} with the {@code RedisURI} as its third argument. */
  static ElementMatcher.Junction<MethodDescription> connectStatefulAsync() {
    return named("connectStatefulAsync").and(takesArgument(2, named(REDIS_URI)));
  }

  /** {@code dispatch(RedisCommand)}. */
  static ElementMatcher.Junction<MethodDescription> dispatch() {
    return named("dispatch").and(takesArguments(1)).and(takesArgument(0, named(REDIS_COMMAND)));
  }

  /** Base with a readable name for the agent's debug output. */
  abstract static class Named implements TypeInstrumentation {
    private final String name;

    Named(String name) {
      this.name = name;
    }

    @Override
    public String toString() {
      return "redis-lettuce(" + name + ")";
    }
  }

  /** The connection addresses. */
  static final class Clients extends Named {
    Clients() {
      super("connectStatefulAsync");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return namedOneOf(CLIENTS);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(connectStatefulAsync(), LettuceConnectAdvice.class.getName());
    }
  }

  /** The command funnel. */
  static final class AsyncCommands extends Named {
    AsyncCommands() {
      super("AbstractRedisAsyncCommands.dispatch");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(ASYNC_COMMANDS);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(dispatch(), LettuceDispatchAdvice.class.getName());
    }
  }

  /** The completion of a command. */
  static final class Commands extends Named {
    Commands() {
      super("AsyncCommand completion");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(ASYNC_COMMAND);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(
          named("completeResult").and(takesArguments(0)), LettuceCompleteAdvice.class.getName());
      transformer.applyAdvice(
          named("completeExceptionally")
              .and(takesArguments(1))
              .and(takesArgument(0, Throwable.class)),
          LettuceFailAdvice.class.getName());
      transformer.applyAdvice(
          named("cancel").and(takesArguments(1)).and(takesArgument(0, boolean.class)),
          LettuceCancelAdvice.class.getName());
    }
  }
}
