/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.micrometer;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * MicrometerModule: identity, no helpers, witness and the matcher on the real Micrometer class
 * files (described with a type pool, nothing loaded).
 */
class MicrometerModuleTest {
  private final MicrometerModule module = new MicrometerModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("micrometer");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.MICROMETER);
    assertThat(module.helperClassNames()).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(1);
  }

  @Test
  @DisplayName("witness: a loader that sees Micrometer, not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "matcher: the MeterRegistry class itself (its constructors), not a subclass such as"
          + " SimpleMeterRegistry")
  void matcher() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(1);
    TypeDescription registry = pool.describe(MicrometerModule.METER_REGISTRY).resolve();
    TypeDescription simple =
        pool.describe("io.micrometer.core.instrument.simple.SimpleMeterRegistry").resolve();
    assertThat(rules.get(0).typeMatcher().matches(registry)).isTrue();
    assertThat(rules.get(0).typeMatcher().matches(simple)).isFalse();
    int constructors = 0;
    for (MethodDescription m : registry.getDeclaredMethods()) {
      if (m.isConstructor()) {
        constructors++;
      }
    }
    assertThat(constructors).isGreaterThanOrEqualTo(1);
  }
}
