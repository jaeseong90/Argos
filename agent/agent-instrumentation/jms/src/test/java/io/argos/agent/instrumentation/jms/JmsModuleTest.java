/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jms;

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
import net.bytebuddy.pool.TypePool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * JmsModule: identity, helpers, witness and the matchers on the real Spring JMS 5.3 (javax) class
 * files (described with a type pool, nothing loaded).
 */
class JmsModuleTest {
  private final JmsModule module = new JmsModule();
  private final TypePool pool = TypePool.Default.of(getClass().getClassLoader());

  @Test
  void identity() {
    assertThat(module.id()).isEqualTo("jms");
    assertThat(module.moduleId()).isEqualTo(ModuleIds.JMS);
    assertThat(module.helperClassNames())
        .containsExactly(
            JmsHelperCommon.class.getName(),
            JmsHelperJavax.class.getName(),
            JmsHelperJakarta.class.getName());
    assertThat(HelperClasses.problems(module)).isEmpty();
    assertThat(module.libraryVersionRange()).hasSize(2);
  }

  @Test
  @DisplayName("witness: a loader that sees javax.jms (or jakarta.jms), not an empty one")
  void witness() throws Exception {
    assertThat(module.witness().matches(getClass().getClassLoader())).isTrue();
    try (URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
      assertThat(module.witness().matches(empty)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "matchers: Spring's @JmsListener adapter (MessageListener and SessionAwareMessageListener):"
          + " both onMessage methods with the javax advice, none with the jakarta one; not the"
          + " interfaces")
  void matchers() {
    List<TypeInstrumentation> rules = module.types();
    assertThat(rules).hasSize(1);
    TypeDescription adapter =
        pool.describe("org.springframework.jms.listener.adapter.MessagingMessageListenerAdapter")
            .resolve();
    TypeDescription base =
        pool.describe("org.springframework.jms.listener.adapter.AbstractAdaptableMessageListener")
            .resolve();
    TypeDescription listener = pool.describe("javax.jms.MessageListener").resolve();
    assertThat(rules.get(0).typeMatcher().matches(adapter)).isTrue();
    assertThat(rules.get(0).typeMatcher().matches(base)).isTrue();
    assertThat(rules.get(0).typeMatcher().matches(listener)).isFalse();

    List<String> javax = new ArrayList<String>();
    List<String> jakarta = new ArrayList<String>();
    for (TypeDescription type : new TypeDescription[] {adapter, base}) {
      for (MethodDescription m : type.getDeclaredMethods()) {
        if (JmsModule.onMessage(JmsModule.JAVAX).matches(m)) {
          javax.add(m.toString());
        }
        if (JmsModule.onMessage(JmsModule.JAKARTA).matches(m)) {
          jakarta.add(m.toString());
        }
      }
    }
    assertThat(javax).hasSize(2);
    assertThat(javax).anyMatch(d -> d.contains("javax.jms.Session"));
    assertThat(jakarta).isEmpty();
  }
}
