/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import static io.argos.agent.instrumentation.api.SafeMatchers.safeImplements;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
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
 * MongoDB commands of the Java sync driver ({@code mongodb-driver-sync} 4.x and 5.x, and Spring
 * Data MongoDB's sync path, which uses it) as outgoing-call steps and statistics (F-A37, ADR-0010
 * C-281 (1)): host {@code mongodb://host:port} of the server the command went to, operation {@code
 * <command> <collection>} ({@code find orders}; the command name alone without a collection).
 * Filters, documents, values and the bodies of authentication commands are never read.
 *
 * <p>One hook point for every 4.x and 5.x version, the driver's public command monitoring API:
 *
 * <ul>
 *   <li>{@code MongoClientSettings.Builder.build()}, through which every client's settings pass
 *       ({@code MongoClients.create}, Spring Boot's auto-configuration, a builder copied from other
 *       settings): the agent's {@code CommandListener} is added once ({@link
 *       MongoSettingsBuildAdvice}, {@link MongoCommandListenerHelper}). The driver calls it on the
 *       application thread before and after every command it sends, with the server address of the
 *       connection; it hands an empty document for the security-sensitive commands (authentication,
 *       user management).
 *   <li>the waits for a server of the driver's cluster ({@code
 *       com.mongodb.internal.connection.Cluster}, an interface of 4.0 and later): {@code
 *       selectServer}, whose signature differs between 4.x and 5.x (matched by name), and the
 *       blocking {@code getDescription()} of 4.x. A sync operation that finds no server (all
 *       servers down: the wait of {@code serverSelectionTimeoutMS}) sends no command, so each wait
 *       that times out becomes one failed step {@code (server selection)} of the first seed host,
 *       classified CONNECT_FAIL ({@link MongoSelectServerAdvice}, {@link MongoClusterHelper}).
 * </ul>
 *
 * The reactive streams driver (its commands complete on the driver's threads) and the 3.x legacy
 * driver are outside 1.0. Library types appear only in the helpers.
 */
public final class MongoModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.MONGODB;

  static final String SETTINGS_BUILDER = "com.mongodb.MongoClientSettings$Builder";
  static final String COMMAND_LISTENER = "com.mongodb.event.CommandListener";

  /** The cluster interface; {@code com.mongodb.connection.Cluster} before 4.0 (3.x). */
  static final String CLUSTER = "com.mongodb.internal.connection.Cluster";

  @Override
  public String id() {
    return "mongodb";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  /**
   * A loader that sees the 4.0+ driver core (the internal cluster interface moved there in 4.0).
   */
  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(SETTINGS_BUILDER, COMMAND_LISTENER, CLUSTER);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Arrays.<TypeInstrumentation>asList(new Settings(), new Clusters());
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(MongoModule.class, "MongoCommandListenerHelper", "MongoClusterHelper");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {"org.mongodb:mongodb-driver-sync 4.0-5.8 (tested 4.0.6, 5.5.2, 5.8.1)"};
  }

  /** {@code MongoClientSettings.Builder.build()}. */
  static ElementMatcher.Junction<MethodDescription> build() {
    return named("build").and(takesArguments(0)).and(not(isStatic()));
  }

  /**
   * The waits of a cluster class for a server: {@code selectServer(..)} (4.x: one argument, 5.x:
   * two) and the blocking {@code getDescription()} of 4.x (the implicit session's check for a
   * connected cluster; 5.x has only the non-blocking {@code getCurrentDescription()}).
   */
  static ElementMatcher.Junction<MethodDescription> selectServer() {
    return named("selectServer")
        .or(named("getDescription").and(takesArguments(0)))
        .and(not(isAbstract()))
        .and(not(isStatic()));
  }

  /** Base with a readable name for the agent's debug output. */
  abstract static class Named implements TypeInstrumentation {
    private final String name;

    Named(String name) {
      this.name = name;
    }

    @Override
    public String toString() {
      return "mongodb(" + name + ")";
    }
  }

  /** The settings builder: the command listener is added at {@code build()}. */
  static final class Settings extends Named {
    Settings() {
      super("MongoClientSettings.Builder.build");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(SETTINGS_BUILDER);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(build(), MongoSettingsBuildAdvice.class.getName());
    }
  }

  /** The cluster classes: a failed server selection is a failed step. */
  static final class Clusters extends Named {
    Clusters() {
      super("Cluster.selectServer");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return not(isInterface()).and(safeImplements(named(CLUSTER)));
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(selectServer(), MongoSelectServerAdvice.class.getName());
    }
  }
}
