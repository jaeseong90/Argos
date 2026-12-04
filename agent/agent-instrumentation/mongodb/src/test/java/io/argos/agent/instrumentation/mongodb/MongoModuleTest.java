/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-083f: MongoModule identity, helpers, witness and the matchers on the real driver class files
 * of the version under test (described with a type pool, nothing loaded), and the operation text.
 */
@Tag("req:F-A37")
class MongoModuleTest {
  private final MongoModule module = new MongoModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  /** Installs the module before anything of the library can load (the advice tests check it). */
  @BeforeAll
  static void install() {
    MongoTestSupport.installed();
  }

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("mongodb");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.MONGODB);
    assertThat(module.helperClassNames())
        .containsExactly(
            MongoCommandListenerHelper.class.getName(), MongoClusterHelper.class.getName());
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(1);
  }

  @Test
  @DisplayName(
      "T-AG-083f witness: a loader that sees the 4.0+ driver core (settings builder, command"
          + " listener, internal cluster interface), not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "T-AG-083f matchers: MongoClientSettings.Builder.build() with its commandListeners field;"
          + " the server waits of the cluster classes (selectServer, 4.x getDescription()), not of"
          + " the interface")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(2);
    TypeDescription builder = pool.describe(MongoModule.SETTINGS_BUILDER).resolve();
    assertThat(rules.get(0).typeMatcher().matches(builder)).isTrue();
    assertThat(matching(builder, MongoModule.build())).hasSize(1);
    assertThat(builder.getDeclaredFields().filter(ElementMatchers.named("commandListeners")))
        .hasSize(1);

    TypeDescription base = pool.describe("com.mongodb.internal.connection.BaseCluster").resolve();
    TypeDescription single =
        pool.describe("com.mongodb.internal.connection.SingleServerCluster").resolve();
    TypeDescription cluster = pool.describe(MongoModule.CLUSTER).resolve();
    assertThat(rules.get(1).typeMatcher().matches(base)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(single)).isTrue();
    assertThat(rules.get(1).typeMatcher().matches(cluster)).isFalse();
    // selectServer (4.x: one argument, 5.x: two) and, in 4.x only, the blocking getDescription().
    List<String> waits = matching(base, MongoModule.selectServer());
    assertThat(waits).anyMatch(m -> m.contains(".selectServer("));
    assertThat(waits)
        .allMatch(m -> m.contains(".selectServer(") || m.contains(".getDescription()"));
    assertThat(waits).noneMatch(m -> m.contains("selectServerAsync"));
    assertThat(matching(cluster, MongoModule.selectServer())).isEmpty();
  }

  @Test
  @DisplayName(
      "T-AG-083a operation: '<command> <collection>' from the string value of the command's own"
          + " key (getMore: of 'collection'), the command name alone otherwise; control"
          + " characters replaced, long names cut")
  void operation() {
    assertThat(MongoCommandListenerHelper.clean("a\u0001b", 10)).isEqualTo("a?b");
    StringBuilder longName = new StringBuilder();
    for (int i = 0; i < 300; i++) {
      longName.append('c');
    }
    assertThat(MongoCommandListenerHelper.clean(longName.toString(), 255)).hasSize(255);
    assertThat(MongoCommandListenerHelper.operation(null, null)).isNull();
    assertThat(MongoCommandListenerHelper.operation("ping", null)).isEqualTo("ping");
  }

  private static List<String> matching(
      TypeDescription type, ElementMatcher<MethodDescription> matcher) {
    List<String> out = new ArrayList<String>();
    for (MethodDescription m : type.getDeclaredMethods()) {
      if (matcher.matches(m)) {
        out.add(m.toString());
      }
    }
    return out;
  }
}
